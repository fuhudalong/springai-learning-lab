package com.learning.ai.core.context;

import com.learning.ai.core.protocol.HistoryEntry;
import com.learning.ai.core.protocol.HistoryEventType;
import com.learning.ai.core.protocol.RunStatus;
import com.learning.ai.core.scene.SceneState;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 上下文投影器（对标 ba/host/prompting + sessions/context 的核心原则，纯 Java 无框架依赖）。
 *
 * <h3>核心设计（Step 1 上下文工程）</h3>
 * <ol>
 *   <li><b>静态 / 动态分层（KV Cache 友好）</b>：{@code SystemMessage} 永远保持纯静态不变；
 *       会随每轮变化的 {@link SceneState} 与 {@code @知识库} 路由说明挂在本轮 {@code UserMessage} 的 {@code <turn_context>} 中，
 *       确保前置历史前缀字节级稳定，最大化命中大模型 Prompt Prefix KV Cache；</li>
 *   <li><b>脏轮次隔离 + 近期工具摘要</b>：按完整轮次（Turn）投影历史——过滤 {@code FAILED} 崩溃脏轮、
 *       清晰标注 {@code CANCELLED} 中断轮，并为最近 3 轮附带紧凑的 {@code TOOL_RESULT} 要点，避免模型“转头忘坐标/忘检索结果”；</li>
 *   <li><b>按估算 Token 预算按完整 Turn 裁剪</b>：从最新轮往回按 Token 预算保留完整问答对，绝不腰斩对话；</li>
 *   <li><b>循环内早期长工具输出折叠</b>：单轮多步推理中自动折叠 2 步之前的超长工具响应，防止上下文滚雪球爆窗。</li>
 * </ol>
 */
public class ContextProjector {

    public static final int DEFAULT_MAX_HISTORY_TOKENS = 6_000;
    public static final int DEFAULT_MAX_HISTORY_TURNS = 20;
    public static final int DEFAULT_MAX_TOOL_OUTPUT_CHARS = 4_000;

    private static final int RECENT_TOOL_DIGEST_TURNS = 3;
    private static final int MAX_DIGESTS_PER_TURN = 8;
    private static final int MAX_DIGEST_CHARS = 160;
    private static final int FOLD_TOOL_OUTPUT_THRESHOLD = 800;
    private static final int FOLD_TOOL_OUTPUT_HEAD_CHARS = 300;
    private static final int TURN_FRAMING_OVERHEAD_TOKENS = 16;

    private final int maxHistoryTokens;
    private final int maxHistoryTurns;
    private final int maxToolOutputChars;

    public ContextProjector() {
        this(DEFAULT_MAX_HISTORY_TOKENS, DEFAULT_MAX_HISTORY_TURNS, DEFAULT_MAX_TOOL_OUTPUT_CHARS);
    }

    public ContextProjector(int maxHistoryTokens, int maxHistoryTurns, int maxToolOutputChars) {
        this.maxHistoryTokens = Math.max(400, maxHistoryTokens);
        this.maxHistoryTurns = Math.max(1, maxHistoryTurns);
        this.maxToolOutputChars = Math.max(200, maxToolOutputChars);
    }

    /**
     * 便捷重载：无额外动态上下文块时（如子智能体独立上下文）直接调用。
     */
    public List<Message> project(
            String staticSystemPrompt,
            List<HistoryEntry> historyEntries,
            SceneState currentScene,
            String currentUserInput
    ) {
        return project(staticSystemPrompt, historyEntries, currentScene, null, currentUserInput);
    }

    /**
     * 将纯静态系统提示词 + 清洗并按预算裁剪的历史轮次 + 本轮动态上下文块（地球状态 / 知识库）+ 用户输入，
     * 投影为喂给大模型的 Message 列表。
     */
    public List<Message> project(
            String staticSystemPrompt,
            List<HistoryEntry> historyEntries,
            SceneState currentScene,
            String dynamicContextNote,
            String currentUserInput
    ) {
        List<Message> messages = new ArrayList<>();

        // 1. 纯静态 SystemMessage：跨轮次一字不变，确保前置 KV Cache 命中
        messages.add(new SystemMessage(staticSystemPrompt != null ? staticSystemPrompt : ""));

        // 2. 将线性事件流重组为按完整 Turn 清洗后的历史轮次，再按估算 Token 预算从新往旧选取
        List<ProjectedTurn> cleanTurns = extractCleanTurns(historyEntries);
        List<ProjectedTurn> keptTurns = selectTurnsWithinBudget(cleanTurns);
        int omittedTurns = cleanTurns.size() - keptTurns.size();

        int digestStartIdx = Math.max(0, keptTurns.size() - RECENT_TOOL_DIGEST_TURNS);
        for (int i = 0; i < keptTurns.size(); i++) {
            ProjectedTurn turn = keptTurns.get(i);
            boolean includeDigests = (i >= digestStartIdx);
            messages.add(new UserMessage(turn.userText));
            messages.add(new AssistantMessage(turn.renderAssistantText(includeDigests)));
        }

        // 3. 动态上下文块（最新 SceneState + @知识库 + 历史裁剪提示）紧贴本轮用户输入，既不破坏前置缓存又增强近期注意力
        messages.add(new UserMessage(buildCurrentUserMessage(
                currentScene, dynamicContextNote, omittedTurns, currentUserInput
        )));
        return messages;
    }

    /**
     * 单次工具输出硬截断保护：防止单次检索/查询返回超大文本撑爆上下文。
     */
    public String truncateToolOutput(String raw) {
        if (raw == null || raw.length() <= maxToolOutputChars) {
            return raw == null ? "" : raw;
        }
        int omitted = raw.length() - maxToolOutputChars;
        return raw.substring(0, maxToolOutputChars)
                + "\n...[已截断，共省略 " + omitted + " 字符；请缩小查询范围或按需分步查询]";
    }

    /**
     * 单轮多步循环内的“早期工具输出折叠”（借鉴 ba Inline Archive 思想）：
     * 保留最近 {@code keepRecentToolTurns} 步的工具原始响应；更早且超过 800 字符的工具输出仅保留头部 300 字符，
     * 不修改数据库原日志，只压缩发给下一步大模型的内存视图。
     */
    public List<Message> foldStaleToolOutputs(List<Message> messages, int keepRecentToolTurns) {
        if (messages == null || messages.isEmpty()) {
            return List.of();
        }
        int safeKeep = Math.max(1, keepRecentToolTurns);
        List<Integer> toolMsgIndices = new ArrayList<>();
        for (int i = 0; i < messages.size(); i++) {
            if (messages.get(i) instanceof ToolResponseMessage) {
                toolMsgIndices.add(i);
            }
        }
        if (toolMsgIndices.size() <= safeKeep) {
            return messages;
        }

        int foldUpTo = toolMsgIndices.get(toolMsgIndices.size() - safeKeep - 1);
        List<Message> out = new ArrayList<>(messages.size());
        for (int i = 0; i < messages.size(); i++) {
            Message msg = messages.get(i);
            if (i <= foldUpTo && msg instanceof ToolResponseMessage trm) {
                out.add(foldToolResponseMessage(trm));
            } else {
                out.add(msg);
            }
        }
        return out;
    }

    /**
     * 零依赖中英混排 Token 轻量估算器（中文按 ~0.7 token/字、ASCII 按 ~0.28 token/字符，再乘 1.15 安全冗余系数）。
     */
    public static int estimateTokens(String text) {
        if (text == null || text.isEmpty()) {
            return 0;
        }
        double raw = 0.0;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            raw += (c <= 0x7F) ? 0.28 : 0.70;
        }
        return Math.max(1, (int) Math.ceil(raw * 1.15));
    }

    private ToolResponseMessage foldToolResponseMessage(ToolResponseMessage original) {
        boolean changed = false;
        List<ToolResponseMessage.ToolResponse> next = new ArrayList<>(original.getResponses().size());
        for (ToolResponseMessage.ToolResponse resp : original.getResponses()) {
            String data = resp.responseData();
            if (data != null && data.length() > FOLD_TOOL_OUTPUT_THRESHOLD) {
                int omitted = data.length() - FOLD_TOOL_OUTPUT_HEAD_CHARS;
                String folded = data.substring(0, FOLD_TOOL_OUTPUT_HEAD_CHARS)
                        + "\n...[早期步骤工具输出已自动折叠，省略 " + omitted + " 字符；最新地图状态见 <turn_context>]";
                next.add(new ToolResponseMessage.ToolResponse(resp.id(), resp.name(), folded));
                changed = true;
            } else {
                next.add(resp);
            }
        }
        return changed ? ToolResponseMessage.builder().responses(next).build() : original;
    }

    private List<ProjectedTurn> extractCleanTurns(List<HistoryEntry> historyEntries) {
        if (historyEntries == null || historyEntries.isEmpty()) {
            return List.of();
        }
        List<ProjectedTurn> turns = new ArrayList<>();
        ProjectedTurn current = null;

        for (HistoryEntry entry : historyEntries) {
            if (entry == null || entry.eventType() == null) {
                continue;
            }
            switch (entry.eventType()) {
                case USER_MESSAGE -> {
                    if (current != null && current.isUsable()) {
                        turns.add(current);
                    }
                    String text = entry.content() != null ? entry.content().trim() : "";
                    current = text.isEmpty() ? null : new ProjectedTurn(text);
                }
                case TOOL_RESULT -> {
                    if (current != null && current.toolDigests.size() < MAX_DIGESTS_PER_TURN) {
                        String toolName = entry.payload() != null && entry.payload().get("tool") != null
                                ? String.valueOf(entry.payload().get("tool"))
                                : "";
                        // updatePlan 仅用于前端进度条展示，不占历史上下文预算
                        if (!"updatePlan".equals(toolName)) {
                            String digest = compactDigest(entry.content());
                            if (!digest.isEmpty()) {
                                current.toolDigests.add(digest);
                            }
                        }
                    }
                }
                case FINAL -> {
                    if (current != null) {
                        current.finalStatus = entry.runStatus() != null ? entry.runStatus() : RunStatus.COMPLETED;
                        current.finalText = entry.content() != null ? entry.content().trim() : "";
                        if (current.isUsable()) {
                            turns.add(current);
                        }
                        current = null;
                    }
                }
                default -> {
                    // THINKING / TOOL_CALL / SCENE_PATCH 不直接投影为对话气泡
                }
            }
        }
        // 处理进程异常退出未写入 FINAL 的悬挂轮次：若有实际工具执行则按中断轮保留，纯空轮直接丢弃防连续 UserMessage
        if (current != null && current.isUsable()) {
            turns.add(current);
        }
        return turns;
    }

    private List<ProjectedTurn> selectTurnsWithinBudget(List<ProjectedTurn> cleanTurns) {
        if (cleanTurns.isEmpty()) {
            return List.of();
        }
        List<ProjectedTurn> reversedKept = new ArrayList<>();
        int usedTokens = 0;
        int total = cleanTurns.size();

        for (int i = total - 1; i >= 0; i--) {
            if (reversedKept.size() >= maxHistoryTurns) {
                break;
            }
            ProjectedTurn turn = cleanTurns.get(i);
            boolean includeDigests = (reversedKept.size() < RECENT_TOOL_DIGEST_TURNS);
            int turnTokens = estimateTokens(turn.userText)
                    + estimateTokens(turn.renderAssistantText(includeDigests))
                    + TURN_FRAMING_OVERHEAD_TOKENS;

            // 至少保留最近 1 轮有效对话，避免超长单轮导致历史完全为空
            if (!reversedKept.isEmpty() && usedTokens + turnTokens > maxHistoryTokens) {
                break;
            }
            reversedKept.add(turn);
            usedTokens += turnTokens;
        }
        Collections.reverse(reversedKept);
        return reversedKept;
    }

    private static String buildCurrentUserMessage(
            SceneState currentScene,
            String dynamicContextNote,
            int omittedTurns,
            String currentUserInput
    ) {
        String safeInput = currentUserInput != null ? currentUserInput : "";
        boolean hasScene = currentScene != null;
        boolean hasNote = dynamicContextNote != null && !dynamicContextNote.isBlank();
        if (!hasScene && !hasNote && omittedTurns <= 0) {
            return safeInput;
        }

        StringBuilder sb = new StringBuilder("<turn_context>\n");
        if (omittedTurns > 0) {
            sb.append("注：更早的 ").append(omittedTurns)
                    .append(" 轮历史对话已因上下文预算省略，当前地球最新状态以下方摘要为准。\n\n");
        }
        if (hasScene) {
            sb.append("【当前地球实时状态摘要（自动注入，以此为最新真相）】\n")
                    .append(currentScene.toSummaryText())
                    .append("\n");
        }
        if (hasNote) {
            sb.append(dynamicContextNote.trim()).append("\n");
        }
        sb.append("</turn_context>\n\n").append(safeInput);
        return sb.toString();
    }

    private static String compactDigest(String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        String flat = raw.replaceAll("\\s+", " ").trim();
        if (flat.length() <= MAX_DIGEST_CHARS) {
            return flat;
        }
        return flat.substring(0, MAX_DIGEST_CHARS) + "…";
    }

    private static final class ProjectedTurn {
        final String userText;
        final List<String> toolDigests = new ArrayList<>();
        RunStatus finalStatus;
        String finalText;

        ProjectedTurn(String userText) {
            this.userText = userText;
        }

        boolean isUsable() {
            // FAILED 轮次（如 429/500/超时异常）直接丢弃，绝不污染模型对话上下文；
            // 若该轮失败前曾执行过地图工具，其结果已通过 SCENE_PATCH 体现在最新 SceneState 中。
            if (finalStatus == RunStatus.FAILED) {
                return false;
            }
            if (finalStatus == RunStatus.COMPLETED) {
                return finalText != null && !finalText.isBlank();
            }
            if (finalStatus == RunStatus.CANCELLED) {
                return true;
            }
            // 未写 FINAL 的崩溃悬挂轮：仅当有工具执行痕迹时按中断轮保留，否则丢弃保证 user/assistant 严格交替
            return !toolDigests.isEmpty();
        }

        String renderAssistantText(boolean includeDigests) {
            StringBuilder sb = new StringBuilder();
            if (includeDigests && !toolDigests.isEmpty()) {
                sb.append("[本轮工具执行要点]\n");
                for (String d : toolDigests) {
                    sb.append("- ").append(d).append("\n");
                }
                sb.append("\n");
            }
            if (finalStatus == RunStatus.CANCELLED || finalStatus == null) {
                sb.append("[本轮任务已被中途停止；若地球已有部分变更，请以当前实时场景摘要为准]");
            } else {
                sb.append(finalText);
            }
            return sb.toString().trim();
        }
    }
}
