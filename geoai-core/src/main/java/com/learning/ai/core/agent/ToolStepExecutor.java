package com.learning.ai.core.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.learning.ai.core.context.ContextProjector;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.tool.ToolCallback;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 单步工具逐个执行器（包级私有，零领域耦合，取代原先黑盒整批执行的 {@code ToolCallingManager}）。
 *
 * <h3>核心职责</h3>
 * <ol>
 *   <li><b>逐个执行与单工具自愈</b>：一步多个工具调用互不连坐，参数错误或异常只针对单工具回传自愈提示；</li>
 *   <li><b>精细可观测</b>：每个工具独立统计执行耗时 {@code durationMs}，跑完 1 个立刻落库并推事件；</li>
 *   <li><b>预留 Hook 切点</b>：后续可直接在此挂载 {@code PreToolUse / PostToolUse} 生命周期管道。</li>
 * </ol>
 */
final class ToolStepExecutor {

    private static final Logger log = LoggerFactory.getLogger(ToolStepExecutor.class);
    private static final ObjectMapper JSON = new ObjectMapper();

    private final ContextProjector contextProjector;

    ToolStepExecutor(ContextProjector contextProjector) {
        this.contextProjector = contextProjector;
    }

    /**
     * 将 ToolCallback 数组按工具名索引为字典，方便按名字 O(1) 查找执行。
     */
    static Map<String, ToolCallback> indexCallbacks(ToolCallback[] callbacks) {
        Map<String, ToolCallback> map = new LinkedHashMap<>();
        if (callbacks != null) {
            for (ToolCallback cb : callbacks) {
                if (cb != null && cb.getToolDefinition() != null) {
                    map.put(cb.getToolDefinition().name(), cb);
                }
            }
        }
        return map;
    }

    /**
     * 逐个执行本步模型请求的全部 toolCalls，并返回拼好 ToolResponseMessage 的下一轮对话历史。
     */
    List<Message> executeTools(
            int step,
            Prompt currentPrompt,
            ChatResponse chatResponse,
            Map<String, ToolCallback> callbackMap,
            RunContext ctx,
            RunJournal journal
    ) {
        AssistantMessage assistantMessage = chatResponse.getResult().getOutput();
        List<AssistantMessage.ToolCall> toolCalls = assistantMessage.getToolCalls();
        List<ToolResponseMessage.ToolResponse> responses = new ArrayList<>(toolCalls.size());

        for (AssistantMessage.ToolCall tc : toolCalls) {
            if (ctx.isCancelled()) {
                break;
            }

            journal.recordToolCall(step, tc);
            long startNs = System.nanoTime();

            String toolName = tc.name();
            ToolCallback callback = callbackMap.get(toolName);
            String responseForModel;
            String summaryForHistory;

            if (callback == null) {
                String feedback = "未知工具 [" + toolName + "]，请从当前可用工具列表中选择正确的工具名重新调用。";
                responseForModel = feedback;
                summaryForHistory = "[未知工具自愈] " + feedback;
            } else {
                try {
                    String safeJsonArgs = (tc.arguments() == null || tc.arguments().isBlank())
                            ? "{}"
                            : tc.arguments();
                    // Spring AI 默认会把 String 返回值再做一次 JSON 序列化（套上双引号并转义 \n，如 "\"结果\\n...\""），
                    // 这里自动剥离外层多余 JSON 引号，既让前端轨迹可读，也防止 DeepSeek-V3 模仿转义字符串幻觉出假工具结果！
                    String rawResult = unwrapJsonString(callback.call(safeJsonArgs));
                    String truncated = contextProjector.truncateToolOutput(rawResult);
                    responseForModel = truncated;
                    summaryForHistory = toolName + ": " + truncated;
                } catch (Exception ex) {
                    String errMsg = ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName();
                    log.warn("[Agent] session={} runId={} step={} tool={} 参数解析或执行异常，触发单工具自愈: {}",
                            ctx.sessionId(), ctx.runId(), step, toolName, errMsg);
                    responseForModel = "工具 [" + toolName
                            + "] 参数解析或执行失败（请务必使用标准双引号 JSON 并核对参数名与类型后重试）：" + errMsg;
                    summaryForHistory = "[已触发自愈重调] " + toolName + ": " + errMsg;
                }
            }

            long durationMs = (System.nanoTime() - startNs) / 1_000_000L;
            journal.recordToolResult(step, toolName, summaryForHistory, durationMs);
            responses.add(new ToolResponseMessage.ToolResponse(tc.id(), toolName, responseForModel));
        }

        // 构造回喂给下一步大模型的历史消息：工具调用步的 AssistantMessage 保持 content=""、只保留纯净 toolCalls，
        // 严格对齐 DeepSeek-V3 / Qwen / OpenAI 的 Function Calling 训练分布，防止多步循环中途退化成纯文本伪造 JSON！
        AssistantMessage cleanToolCallTurn = AssistantMessage.builder()
                .content("")
                .toolCalls(toolCalls)
                .build();

        List<Message> nextHistory = new ArrayList<>(currentPrompt.getInstructions());
        nextHistory.add(cleanToolCallTurn);
        nextHistory.add(ToolResponseMessage.builder().responses(responses).build());
        return nextHistory;
    }

    private static String unwrapJsonString(String raw) {
        if (raw == null) {
            return "";
        }
        String trimmed = raw.trim();
        if (trimmed.length() >= 2 && trimmed.startsWith("\"") && trimmed.endsWith("\"")) {
            try {
                return JSON.readValue(trimmed, String.class);
            } catch (Exception ignored) {
                // 非标准 JSON 字符串则原样保留
            }
        }
        return raw;
    }
}
