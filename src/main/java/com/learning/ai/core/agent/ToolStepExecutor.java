package com.learning.ai.core.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.learning.ai.core.context.ContextProjector;
import com.learning.ai.core.model.MapAction;
import com.learning.ai.core.tool.GeoAgentTools;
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
 * 单步工具逐个执行器（包级私有，取代原先黑盒整批执行的 {@code ToolCallingManager}）。
 *
 * <h3>为什么要改成“逐个执行”而不是整批执行？</h3>
 * <ol>
 *   <li><b>彻底修复部分成功状态分叉 Bug</b>：假设模型一步同时发起 3 个工具调用，前 2 个成功、第 3 个 JSON 格式错误——
 *       逐个执行能保证前 2 个正常落库并推给前端渲染，只针对第 3 个回传自愈错误，模型不会误以为前 2 个也失败而重复标绘；</li>
 *   <li><b>精细可观测</b>：每个工具都有自己独立的执行耗时 {@code durationMs}，跑完 1 个前端地球立刻动 1 个；</li>
 *   <li><b>预留 Hook 切点</b>：对标 {@code ba/core/hooks.py}，未来加高危工具审批（PreToolUse）或结果审计（PostToolUse）直接挂在单次调用前后即可。</li>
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
            GeoAgentTools geoTools,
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
            int beforeActionCount = geoTools.getActions().size();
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
            List<MapAction> currentActions = geoTools.getActions();
            List<MapAction> deltaActions = List.copyOf(currentActions.subList(beforeActionCount, currentActions.size()));

            // 每完成 1 个工具调用，立刻落库并把新增地图动作推给前端 Cesium
            journal.recordToolResult(step, toolName, summaryForHistory, durationMs, deltaActions);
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
