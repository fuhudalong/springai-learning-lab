package com.harness.core.context;

import com.harness.core.context.HistoryTurnParser.CompactionAnchor;
import com.harness.core.context.HistoryTurnParser.ProjectedTurn;
import com.harness.core.model.ContextBlock;
import com.harness.core.model.HistoryEntry;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

/**
 * 纯通用上下文投影门面（目录式主类，零业务领域耦合，对标 ba/host/prompting + sessions/context）。
 *
 * <h3>核心流水线（细节下沉至同包协作者 {@link HistoryTurnParser} 与 {@link InLoopOutputFolder}）</h3>
 * <ol>
 *   <li><b>静态前缀（KV Cache 友好）</b>：{@code SystemMessage} 跨轮次一字不变；</li>
 *   <li><b>压缩检查点锚点</b>：若有 {@code COMPACTION} 事件，紧跟系统提示后放入稳定摘要对，仅投影其后的新轮次；</li>
 *   <li><b>预算裁剪</b>：按估算 Token 预算从新往旧保留完整对话轮次，过滤 {@code FAILED} 脏轮；</li>
 *   <li><b>动态上下文切片</b>：将外部 {@link ContextBlock}（知识库 / 工作区 / MCP）紧贴本轮用户输入拼入 {@code <turn_context>}。</li>
 * </ol>
 */
public class ContextProjector {

    public static final int DEFAULT_MAX_HISTORY_TOKENS = 6_000;
    public static final int DEFAULT_COMPACTION_TRIGGER_TOKENS = 4_500;
    public static final int DEFAULT_COMPACTION_KEEP_RECENT_TURNS = 4;
    public static final int DEFAULT_MAX_HISTORY_TURNS = 20;
    public static final int DEFAULT_MAX_TOOL_OUTPUT_CHARS = 4_000;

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

    public int maxHistoryTokens() {
        return maxHistoryTokens;
    }

    /** 便捷重载：无外部动态上下文块时直接调用 */
    public List<Message> project(
            String staticSystemPrompt,
            List<HistoryEntry> historyEntries,
            String currentUserInput
    ) {
        return project(staticSystemPrompt, historyEntries, List.of(), currentUserInput);
    }

    /**
     * 将静态系统提示词 + 压缩锚点摘要 + 预算内历史轮次 + 动态上下文块 + 用户输入，投影为模型 Message 列表。
     */
    public List<Message> project(
            String staticSystemPrompt,
            List<HistoryEntry> historyEntries,
            List<ContextBlock> dynamicBlocks,
            String currentUserInput
    ) {
        List<Message> messages = new ArrayList<>();

        // 1. 纯静态 SystemMessage：跨轮次一字不变，最大化命中前置 KV Cache
        messages.add(new SystemMessage(staticSystemPrompt != null ? staticSystemPrompt : ""));

        // 2. 若存在压缩检查点，紧跟在 SystemMessage 后放稳定摘要前缀对
        CompactionAnchor anchor = HistoryTurnParser.findLatestCompaction(historyEntries);
        int summaryTokens = 0;
        if (anchor != null) {
            String summaryPrompt = anchor.toUserMessageText();
            messages.add(new UserMessage(summaryPrompt));
            messages.add(new AssistantMessage(HistoryTurnParser.SUMMARY_ACK_TEXT));
            summaryTokens = estimateTokens(summaryPrompt)
                    + estimateTokens(HistoryTurnParser.SUMMARY_ACK_TEXT)
                    + HistoryTurnParser.TURN_FRAMING_OVERHEAD_TOKENS;
        }

        // 3. 仅投影压缩锚点之后的新轮次，并按剩余预算从新往旧完整选取
        long afterSeq = anchor != null ? anchor.compactedUpToSeq() : 0L;
        List<ProjectedTurn> cleanTurns = HistoryTurnParser.extractCleanTurns(historyEntries, afterSeq);
        int remainingBudget = Math.max(400, maxHistoryTokens - summaryTokens);
        List<ProjectedTurn> keptTurns = selectTurnsWithinBudget(cleanTurns, remainingBudget);
        int omittedTurns = cleanTurns.size() - keptTurns.size();

        int digestStartIdx = Math.max(0, keptTurns.size() - HistoryTurnParser.RECENT_TOOL_DIGEST_TURNS);
        for (int i = 0; i < keptTurns.size(); i++) {
            ProjectedTurn turn = keptTurns.get(i);
            messages.add(new UserMessage(turn.userText));
            messages.add(new AssistantMessage(turn.renderAssistantText(i >= digestStartIdx)));
        }

        // 4. 动态上下文切片与本轮用户输入合为末条 UserMessage
        messages.add(new UserMessage(buildCurrentUserMessage(dynamicBlocks, omittedTurns, currentUserInput)));
        return messages;
    }

    /** 单次工具输出硬截断保护 */
    public String truncateToolOutput(String raw) {
        return InLoopOutputFolder.truncateToolOutput(raw, maxToolOutputChars);
    }

    /** 单轮多步循环内的早期长工具输出与旧图像自动折叠 */
    public List<Message> foldStaleToolOutputs(List<Message> messages, int keepRecentToolTurns) {
        return InLoopOutputFolder.foldStaleToolOutputs(messages, keepRecentToolTurns);
    }

    /** 零依赖中英混排 Token 轻量估算器 */
    public static int estimateTokens(String text) {
        return HistoryTurnParser.estimateTokens(text);
    }

    private List<ProjectedTurn> selectTurnsWithinBudget(List<ProjectedTurn> cleanTurns, int tokenBudget) {
        if (cleanTurns.isEmpty()) {
            return List.of();
        }
        List<ProjectedTurn> reversedKept = new ArrayList<>();
        int usedTokens = 0;

        for (int i = cleanTurns.size() - 1; i >= 0; i--) {
            if (reversedKept.size() >= maxHistoryTurns) {
                break;
            }
            ProjectedTurn turn = cleanTurns.get(i);
            boolean includeDigests = (reversedKept.size() < HistoryTurnParser.RECENT_TOOL_DIGEST_TURNS);
            int turnTokens = estimateTokens(turn.userText)
                    + estimateTokens(turn.renderAssistantText(includeDigests))
                    + HistoryTurnParser.TURN_FRAMING_OVERHEAD_TOKENS;

            if (!reversedKept.isEmpty() && usedTokens + turnTokens > tokenBudget) {
                break;
            }
            reversedKept.add(turn);
            usedTokens += turnTokens;
        }
        Collections.reverse(reversedKept);
        return reversedKept;
    }

    private static String buildCurrentUserMessage(
            List<ContextBlock> dynamicBlocks,
            int omittedTurns,
            String currentUserInput
    ) {
        String safeInput = currentUserInput != null ? currentUserInput : "";
        List<ContextBlock> activeBlocks = dynamicBlocks == null ? List.of() : dynamicBlocks.stream()
                .filter(b -> b != null && b.isPresent())
                .sorted(Comparator.comparingInt(ContextBlock::priority))
                .toList();

        if (activeBlocks.isEmpty() && omittedTurns <= 0) {
            return safeInput;
        }

        StringBuilder sb = new StringBuilder("<turn_context>\n");
        if (omittedTurns > 0) {
            sb.append("注：更早的 ").append(omittedTurns)
                    .append(" 轮历史对话已因上下文预算省略，请以当前最新上下文为准。\n\n");
        }
        for (ContextBlock block : activeBlocks) {
            if (block.title() != null && !block.title().isBlank()) {
                sb.append("【").append(block.title().trim()).append("】\n");
            }
            sb.append(block.content().trim()).append("\n\n");
        }
        sb.append("</turn_context>\n\n").append(safeInput);
        return sb.toString();
    }
}
