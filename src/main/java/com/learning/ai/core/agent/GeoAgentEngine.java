package com.learning.ai.core.agent;

import com.learning.ai.core.context.ContextProjector;
import com.learning.ai.core.model.AgentEvent;
import com.learning.ai.core.model.GeoAgentResponse;
import com.learning.ai.core.model.MapAction;
import com.learning.ai.core.protocol.HistoryEntry;
import com.learning.ai.core.protocol.HistoryEventType;
import com.learning.ai.core.protocol.HistoryStore;
import com.learning.ai.core.protocol.ModelProvider;
import com.learning.ai.core.protocol.ModelRole;
import com.learning.ai.core.protocol.ResolvedModel;
import com.learning.ai.core.protocol.RunStatus;
import com.learning.ai.core.scene.SceneState;
import com.learning.ai.core.tool.GeoAgentTools;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.metadata.Usage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.model.tool.ToolCallingManager;
import org.springframework.ai.model.tool.ToolExecutionResult;
import org.springframework.ai.support.ToolCallbacks;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * 显式 GeoAI Agent 核心循环引擎（纯 Java 核心层，对标 ba/core/runtime/loop.py）。
 *
 * 边界铁律（由 ArchitectureTest 守门）：
 * - 不加 @Component（由 host.config.AiClientConfig 通过 @Bean 装配）；
 * - 不依赖 host.*、server.*、jakarta.persistence、spring-web；
 * - 所有外部能力通过 core.protocol.{ModelProvider, HistoryStore} SPI 倒置注入；
 * - 单一历史真相：只通过 HistoryStore + ContextProjector 读写上下文，不再依赖 ChatMemory。
 */
public class GeoAgentEngine {

    private static final Logger log = LoggerFactory.getLogger(GeoAgentEngine.class);

    public static final int DEFAULT_MAX_STEPS = 6;

    private static final String SYSTEM_PROMPT = """
            你是 GeoAI 三维地图智能体，能够自主思考并分步调用地图工具完成用户的空间任务。
            工作原则：
            1. 系统已在下方自动注入【当前地球实时状态摘要】（含 entityId、底图风格、环境与镜头），修改或删除已有要素时请优先使用其中的 entityId；必要时也可调用 getScene 重新确认。
            2. 如果只是普通问答、地理科普或闲聊，直接用简洁中文回答，不要调用任何工具。
            3. 如果涉及查看地点、标绘点/线/面、修改颜色/删除要素、算距离、切换底图瓦片/配色风格或昼夜氛围，请按需要依次调用相应工具：
               - 查询地名/景点/建筑的精确经纬度：优先调用 geocode 获取真实 WGS84 坐标，不要凭记忆瞎猜
               - 标记/飞往地点：flyTo / addMarker
               - 画线 / 画面 / 算距离：drawLine / drawPolygon / calculateDistanceKm
               - 精准改色、改名或删除单个要素：updateEntity / removeEntity（需传 entityId）
               - 更换底图数据源（高德影像/高德电子路网/OSM/Carto暗黑/ArcGIS卫星/天地图/自定义 XYZ 瓦片 URL）：switchBasemap
               - 改变底图滤镜配色（暗黑/夜景/蓝图/复古/默认）：updateBasemapStyle
               - 改变太阳光照、昼夜时间、大气雾效：setEnvironment
            4. 同一任务可以连续调用多个工具；每次工具调用参数必须是严格合法的双引号 JSON。
            5. 全部工具执行完毕后，给用户一句清晰简洁的中文总结。
            """;

    private final ModelProvider modelProvider;
    private final HistoryStore historyStore;
    private final ContextProjector contextProjector;
    private final List<Object> externalTools;
    private final ToolCallingManager toolCallingManager;

    public GeoAgentEngine(
            ModelProvider modelProvider,
            HistoryStore historyStore,
            ContextProjector contextProjector,
            List<Object> externalTools
    ) {
        this.modelProvider = modelProvider;
        this.historyStore = historyStore;
        this.contextProjector = contextProjector != null ? contextProjector : new ContextProjector();
        this.externalTools = externalTools != null ? List.copyOf(externalTools) : List.of();
        this.toolCallingManager = ToolCallingManager.builder().build();
    }

    public GeoAgentResponse run(
            String sessionId,
            String runId,
            String userInput,
            int maxSteps,
            BooleanSupplier isCancelled,
            Consumer<AgentEvent> eventSink
    ) {
        int safeMaxSteps = Math.max(1, Math.min(maxSteps, 12));

        // 1. 先从唯一真相源（agent_history）加载历史与重放场景，再追加本轮 USER_MESSAGE
        List<HistoryEntry> priorHistory = historyStore.loadHistory(sessionId);
        SceneState sceneState = historyStore.rebuildSceneState(sessionId);
        historyStore.appendEvent(
                sessionId, runId, RunStatus.RUNNING, HistoryEventType.USER_MESSAGE, userInput, Map.of()
        );

        // 2. 合并每请求内存地图原语（GeoAgentTools）+ 外部注入的宿主工具（如未来的 geocode / PostGIS）
        GeoAgentTools geoTools = new GeoAgentTools(sceneState);
        List<Object> allTools = new ArrayList<>();
        allTools.add(geoTools);
        allTools.addAll(externalTools);

        ToolCallingChatOptions chatOptions = ToolCallingChatOptions.builder()
                .toolCallbacks(ToolCallbacks.from(allTools.toArray()))
                .internalToolExecutionEnabled(false)
                .build();

        // 3. 通过 ContextProjector 投影初始上下文（SystemPrompt + SceneState 摘要 + 最近 K 轮 + 本轮输入）
        List<Message> messages = contextProjector.project(SYSTEM_PROMPT, priorHistory, sceneState, userInput);

        ResolvedModel resolved = modelProvider.resolve(ModelRole.SMART);
        ChatModel chatModel = resolved.chatModel();
        log.info("[Agent] session={} runId={} using endpoint={} ({}) historyCount={} sceneEntities={}",
                sessionId, runId, resolved.endpointId(), resolved.modelName(),
                priorHistory.size(), sceneState.getEntities().size());

        Prompt prompt = new Prompt(messages, chatOptions);

        int step = 0;
        while (step < safeMaxSteps) {
            if (isCancelled.getAsBoolean()) {
                log.info("[Agent] session={} runId={} cancelled before step {}", sessionId, runId, step + 1);
                return new GeoAgentResponse("任务已取消。", geoTools.getActions());
            }
            step++;
            boolean isFinalStep = (step == safeMaxSteps);
            emit(eventSink, AgentEvent.stepStart(step, safeMaxSteps));

            Prompt requestPrompt = prompt;
            if (isFinalStep) {
                List<Message> wrapUpMessages = new ArrayList<>(prompt.getInstructions());
                wrapUpMessages.add(new UserMessage("已到达最大执行步数上限，请停止调用任何工具，直接用简洁中文总结当前已完成的操作与结果。"));
                ToolCallingChatOptions noToolOptions = ToolCallingChatOptions.builder()
                        .internalToolExecutionEnabled(false)
                        .build();
                requestPrompt = new Prompt(wrapUpMessages, noToolOptions);
            }

            long llmStartNs = System.nanoTime();
            ChatResponse chatResponse = chatModel.call(requestPrompt);
            long llmLatencyMs = (System.nanoTime() - llmStartNs) / 1_000_000L;
            Usage usage = (chatResponse != null && chatResponse.getMetadata() != null)
                    ? chatResponse.getMetadata().getUsage()
                    : null;
            int promptTokens = usage != null && usage.getPromptTokens() != null ? usage.getPromptTokens() : 0;
            int completionTokens = usage != null && usage.getCompletionTokens() != null ? usage.getCompletionTokens() : 0;
            int totalTokens = usage != null && usage.getTotalTokens() != null ? usage.getTotalTokens() : 0;

            log.info("[Agent] session={} runId={} step={}/{} model={} llmLatencyMs={} tokens(in={}, out={}, total={})",
                    sessionId, runId, step, safeMaxSteps, resolved.modelName(),
                    llmLatencyMs, promptTokens, completionTokens, totalTokens);

            if (isFinalStep || !chatResponse.hasToolCalls()) {
                String finalText = extractAssistantText(chatResponse);
                String safeFinalText = finalText.isBlank() ? "已完成操作。" : finalText;

                Map<String, Object> finalPayload = new LinkedHashMap<>();
                finalPayload.put("stepsUsed", step);
                finalPayload.put("endpointId", resolved.endpointId());
                finalPayload.put("modelName", resolved.modelName());
                finalPayload.put("llmLatencyMs", llmLatencyMs);
                finalPayload.put("promptTokens", promptTokens);
                finalPayload.put("completionTokens", completionTokens);
                finalPayload.put("totalTokens", totalTokens);

                long finalSeq = historyStore.appendEvent(
                        sessionId, runId, RunStatus.COMPLETED, HistoryEventType.FINAL, safeFinalText, finalPayload
                );
                List<MapAction> allActions = geoTools.getActions();
                emit(eventSink, AgentEvent.finalReply(finalSeq, step, safeMaxSteps, safeFinalText, allActions));
                return new GeoAgentResponse(safeFinalText, allActions);
            }

            AssistantMessage assistantMessage = chatResponse.getResult().getOutput();
            List<AssistantMessage.ToolCall> toolCalls = assistantMessage.getToolCalls();
            for (AssistantMessage.ToolCall tc : toolCalls) {
                historyStore.appendEvent(
                        sessionId, runId, RunStatus.RUNNING, HistoryEventType.TOOL_CALL, tc.name(),
                        Map.of("step", step, "tool", tc.name(), "args", tc.arguments() != null ? tc.arguments() : "")
                );
                emit(eventSink, AgentEvent.toolCall(step, safeMaxSteps, tc.name(), tc.arguments()));
            }

            if (isCancelled.getAsBoolean()) {
                log.info("[Agent] session={} runId={} cancelled before tool execution at step {}", sessionId, runId, step);
                return new GeoAgentResponse("任务已取消。", geoTools.getActions());
            }

            int prevActionCount = geoTools.getActions().size();
            long toolStartNs = System.nanoTime();
            List<Message> nextConversationHistory;
            String toolSummary;
            List<MapAction> newActions;
            String toolLabel = toolCalls.size() == 1 ? toolCalls.get(0).name() : toolCalls.size() + " 个工具";

            // 【可自愈错误兜底】捕获工具参数解析/执行异常，构造对应 tool_call_id 的错误 ToolResponseMessage 喂回模型自愈
            try {
                ToolExecutionResult executionResult = toolCallingManager.executeToolCalls(prompt, chatResponse);
                nextConversationHistory = truncateLatestToolResponses(executionResult.conversationHistory());
                List<MapAction> currentActions = geoTools.getActions();
                newActions = List.copyOf(currentActions.subList(prevActionCount, currentActions.size()));
                toolSummary = contextProjector.truncateToolOutput(extractLatestToolResponseSummary(nextConversationHistory));
            } catch (Exception ex) {
                String errMsg = ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName();
                log.warn("[Agent] session={} runId={} step={} 工具解析/执行异常，回传模型自愈: {}",
                        sessionId, runId, step, errMsg);

                String feedback = "工具调用参数解析或执行失败（请务必使用标准双引号 JSON 且严格匹配参数类型重新调用）：" + errMsg;
                List<ToolResponseMessage.ToolResponse> errorResponses = new ArrayList<>();
                for (AssistantMessage.ToolCall tc : toolCalls) {
                    errorResponses.add(new ToolResponseMessage.ToolResponse(tc.id(), tc.name(), feedback));
                }
                ToolResponseMessage errorMsg = ToolResponseMessage.builder()
                        .responses(errorResponses)
                        .build();

                nextConversationHistory = new ArrayList<>(prompt.getInstructions());
                nextConversationHistory.add(assistantMessage);
                nextConversationHistory.add(errorMsg);
                newActions = List.of();
                toolSummary = "[已触发自愈重调] " + errMsg;
            }
            long durationMs = (System.nanoTime() - toolStartNs) / 1_000_000L;

            Map<String, Object> resultPayload = new LinkedHashMap<>();
            resultPayload.put("step", step);
            resultPayload.put("tool", toolLabel);
            resultPayload.put("durationMs", durationMs);
            historyStore.appendEvent(
                    sessionId, runId, RunStatus.RUNNING, HistoryEventType.TOOL_RESULT, toolSummary, resultPayload
            );
            for (MapAction act : newActions) {
                historyStore.appendMapAction(sessionId, runId, act);
            }

            emit(eventSink, AgentEvent.toolResult(step, safeMaxSteps, toolLabel, toolSummary, durationMs, newActions));
            prompt = new Prompt(nextConversationHistory, chatOptions);
        }

        String fallbackReply = "已达到最大思考步数上限（" + safeMaxSteps + " 步）。";
        long finalSeq = historyStore.appendEvent(
                sessionId, runId, RunStatus.COMPLETED, HistoryEventType.FINAL, fallbackReply,
                Map.of("stepsUsed", safeMaxSteps, "endpointId", resolved.endpointId())
        );
        List<MapAction> allActions = geoTools.getActions();
        emit(eventSink, AgentEvent.finalReply(finalSeq, safeMaxSteps, safeMaxSteps, fallbackReply, allActions));
        return new GeoAgentResponse(fallbackReply, allActions);
    }

    /**
     * 对最新一条 ToolResponseMessage 中的超长返回值执行截断，防止单步工具输出撑爆下一轮模型 Prompt。
     */
    private List<Message> truncateLatestToolResponses(List<Message> history) {
        if (history == null || history.isEmpty()) {
            return history;
        }
        int lastIdx = history.size() - 1;
        Message last = history.get(lastIdx);
        if (!(last instanceof ToolResponseMessage trm)) {
            return history;
        }
        boolean modified = false;
        List<ToolResponseMessage.ToolResponse> truncated = new ArrayList<>(trm.getResponses().size());
        for (ToolResponseMessage.ToolResponse resp : trm.getResponses()) {
            String raw = resp.responseData();
            String safe = contextProjector.truncateToolOutput(raw);
            if (raw != null && !raw.equals(safe)) {
                modified = true;
            }
            truncated.add(new ToolResponseMessage.ToolResponse(resp.id(), resp.name(), safe));
        }
        if (!modified) {
            return history;
        }
        List<Message> copy = new ArrayList<>(history);
        copy.set(lastIdx, ToolResponseMessage.builder().responses(truncated).build());
        return copy;
    }

    private String extractAssistantText(ChatResponse response) {
        if (response == null || response.getResult() == null || response.getResult().getOutput() == null) {
            return "";
        }
        String text = response.getResult().getOutput().getText();
        return text != null ? text : "";
    }

    private String extractLatestToolResponseSummary(List<Message> conversationHistory) {
        for (int i = conversationHistory.size() - 1; i >= 0; i--) {
            Message msg = conversationHistory.get(i);
            if (msg instanceof ToolResponseMessage trm) {
                StringBuilder sb = new StringBuilder();
                for (ToolResponseMessage.ToolResponse resp : trm.getResponses()) {
                    if (!sb.isEmpty()) {
                        sb.append(" | ");
                    }
                    sb.append(resp.name()).append(": ").append(resp.responseData());
                }
                return sb.toString();
            }
        }
        return "";
    }

    private void emit(Consumer<AgentEvent> sink, AgentEvent event) {
        if (sink != null) {
            sink.accept(event);
        }
    }
}
