package com.learning.ai.agent;

import com.learning.ai.llm.ModelRole;
import com.learning.ai.llm.ModelRouter;
import com.learning.ai.model.AgentEvent;
import com.learning.ai.model.GeoAgentResponse;
import com.learning.ai.model.MapAction;
import com.learning.ai.session.SceneState;
import com.learning.ai.session.SessionHistoryService;
import com.learning.ai.tool.GeoAgentTools;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.model.tool.ToolCallingManager;
import org.springframework.ai.model.tool.ToolExecutionResult;
import org.springframework.ai.support.ToolCallbacks;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * 显式 GeoAI Agent 核心循环引擎（对标 ba-lite 设计思想：核心循环不依赖 HTTP / SSE / UI）。
 *
 * 已集成线性事件落库（agent_history）与后端场景状态重放（SceneState）：
 * - 每轮启动前从 agent_history 重放出最新 SceneState 交给 GeoAgentTools；
 * - 每一步的 USER_MESSAGE / TOOL_CALL / TOOL_RESULT / MAP_ACTION / FINAL 按线性 seq 落库；
 * - 刷新页面或撤回到任意 seq 时，前端按后端重放的 replayActions 100% 确定性重建地球。
 */
@Component
public class GeoAgentEngine {

    private static final Logger log = LoggerFactory.getLogger(GeoAgentEngine.class);

    public static final int DEFAULT_MAX_STEPS = 6;

    private static final String SYSTEM_PROMPT = """
            你是一个三维 GIS（CesiumJS）多工具智能助手。
            你拥有一组地图操作、场景查询与空间计算工具，可以根据用户需求**自主决定不调用、调用 1 次或连续调用多个工具**：
            1. 用户要求去某地、标多个点、两点连线、画多边形、清空或复位视角时，直接调用对应工具完成每一步操作。
            2. 当用户想修改或删除已有图形（例如“把刚才那条线改成红色”“删掉故宫那个点”）时，先调用 getScene() 查看已有实体的 entityId，再用 updateEntity / removeEntity 精准操作，不要粗暴 clearMarkers。
            3. 涉及“计算两点距离”时，必须调用 calculateDistanceKm 工具拿到精确结果，不要心算猜测。
            4. 如果用户要求画跨城连线并看清全貌，可以先 addMarker 标起点和终点，再 drawLine 连线，最后 flyTo 到两地中点（跨省约 1500000~2500000 米，同城约 15000~50000 米）。
            5. 所有坐标请使用 WGS84 经纬度。如果只是普通聊天或问答，可以不调用任何工具直接回复。
            6. 当用户想调整地图配色/氛围/画区域时，使用 updateBasemapStyle、setEnvironment、drawPolygon 工具完成。
            7. 工具执行完毕后，用简洁清晰的中文总结你执行了哪些操作以及计算结果。
            """;

    private final ModelRouter modelRouter;
    private final ChatMemory chatMemory;
    private final SessionHistoryService sessionHistoryService;
    private final ToolCallingManager toolCallingManager;

    public GeoAgentEngine(
            ModelRouter modelRouter,
            ChatMemory chatMemory,
            SessionHistoryService sessionHistoryService
    ) {
        this.modelRouter = modelRouter;
        this.chatMemory = chatMemory;
        this.sessionHistoryService = sessionHistoryService;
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
        int safeMaxSteps = (maxSteps > 0) ? maxSteps : DEFAULT_MAX_STEPS;

        // 1. 落库用户消息，并从 agent_history 重放出当前最新地球场景（SceneState）
        sessionHistoryService.appendEvent(sessionId, runId, "running", "USER_MESSAGE", userInput, null);
        SceneState currentScene = sessionHistoryService.rebuildSceneState(sessionId);

        // 每请求创建一个独立的工具实例，持有当前 SceneState 副本，天然线程安全
        GeoAgentTools tools = new GeoAgentTools(currentScene);

        ToolCallingChatOptions chatOptions = ToolCallingChatOptions.builder()
                .toolCallbacks(ToolCallbacks.from(tools))
                .internalToolExecutionEnabled(false)
                .build();

        // 2. 组装初始上下文：System Prompt + 会话历史 + 当前用户输入
        List<Message> messages = new ArrayList<>();
        messages.add(new SystemMessage(SYSTEM_PROMPT));
        List<Message> history = chatMemory.get(sessionId);
        if (history != null && !history.isEmpty()) {
            messages.addAll(history);
        }
        UserMessage currentUserMessage = new UserMessage(userInput);
        messages.add(currentUserMessage);

        ModelRouter.ResolvedModel resolved = modelRouter.resolve(ModelRole.SMART);
        ChatModel chatModel = resolved.chatModel();
        log.info("[Agent] session={} runId={} using endpoint={} ({})",
                sessionId, runId, resolved.endpointId(), resolved.modelName());

        Prompt prompt = new Prompt(messages, chatOptions);

        int step = 0;
        while (step < safeMaxSteps) {
            if (isCancelled.getAsBoolean()) {
                log.info("[Agent] session={} runId={} cancelled before step {}", sessionId, runId, step + 1);
                return new GeoAgentResponse("任务已取消。", tools.getActions());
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

            ChatResponse chatResponse = chatModel.call(requestPrompt);

            if (isFinalStep || !chatResponse.hasToolCalls()) {
                String finalText = extractAssistantText(chatResponse);
                saveTurn(sessionId, currentUserMessage, finalText);

                long finalSeq = sessionHistoryService.appendEvent(
                        sessionId, runId, "completed", "FINAL", finalText,
                        Map.of("stepsUsed", step, "endpointId", resolved.endpointId())
                );
                List<MapAction> allActions = tools.getActions();
                emit(eventSink, AgentEvent.finalReply(finalSeq, step, safeMaxSteps, finalText, allActions));
                return new GeoAgentResponse(finalText, allActions);
            }

            AssistantMessage assistantMessage = chatResponse.getResult().getOutput();
            List<AssistantMessage.ToolCall> toolCalls = assistantMessage.getToolCalls();
            for (AssistantMessage.ToolCall tc : toolCalls) {
                sessionHistoryService.appendEvent(
                        sessionId, runId, "running", "TOOL_CALL", tc.name(),
                        Map.of("step", step, "tool", tc.name(), "args", tc.arguments() != null ? tc.arguments() : "")
                );
                emit(eventSink, AgentEvent.toolCall(step, safeMaxSteps, tc.name(), tc.arguments()));
            }

            if (isCancelled.getAsBoolean()) {
                log.info("[Agent] session={} runId={} cancelled before tool execution at step {}", sessionId, runId, step);
                return new GeoAgentResponse("任务已取消。", tools.getActions());
            }

            int prevActionCount = tools.getActions().size();
            long startNs = System.nanoTime();
            List<Message> nextConversationHistory;
            String toolSummary;
            List<MapAction> newActions;
            String toolLabel = toolCalls.size() == 1 ? toolCalls.get(0).name() : toolCalls.size() + " 个工具";

            // 【可自愈错误兜底】旧写法直接调用，模型偶尔吐出单引号 JSON 等非法参数时会直接打死整轮对话：
            // ToolExecutionResult executionResult = toolCallingManager.executeToolCalls(prompt, chatResponse);
            // 改法：捕获工具参数解析/执行异常，按协议为每个 tool_call.id 构造错误 ToolResponseMessage 喂回模型让其下一轮自我修正！
            try {
                ToolExecutionResult executionResult = toolCallingManager.executeToolCalls(prompt, chatResponse);
                nextConversationHistory = executionResult.conversationHistory();
                List<MapAction> currentActions = tools.getActions();
                newActions = List.copyOf(currentActions.subList(prevActionCount, currentActions.size()));
                toolSummary = extractLatestToolResponseSummary(nextConversationHistory);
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
            long durationMs = (System.nanoTime() - startNs) / 1_000_000L;

            // 落库工具结果与每条新产生的 MAP_ACTION 事件（供刷新与撤回确定性重放）
            Map<String, Object> resultPayload = new LinkedHashMap<>();
            resultPayload.put("step", step);
            resultPayload.put("tool", toolLabel);
            resultPayload.put("durationMs", durationMs);
            sessionHistoryService.appendEvent(sessionId, runId, "running", "TOOL_RESULT", toolSummary, resultPayload);
            for (MapAction act : newActions) {
                sessionHistoryService.appendMapAction(sessionId, runId, act);
            }

            emit(eventSink, AgentEvent.toolResult(step, safeMaxSteps, toolLabel, toolSummary, durationMs, newActions));
            prompt = new Prompt(nextConversationHistory, chatOptions);
        }

        String fallbackReply = "已达到最大思考步数上限（" + safeMaxSteps + " 步）。";
        saveTurn(sessionId, currentUserMessage, fallbackReply);
        long finalSeq = sessionHistoryService.appendEvent(
                sessionId, runId, "completed", "FINAL", fallbackReply, Map.of("stepsUsed", safeMaxSteps)
        );
        List<MapAction> allActions = tools.getActions();
        emit(eventSink, AgentEvent.finalReply(finalSeq, safeMaxSteps, safeMaxSteps, fallbackReply, allActions));
        return new GeoAgentResponse(fallbackReply, allActions);
    }

    private void saveTurn(String sessionId, UserMessage userMessage, String assistantText) {
        String safeReply = (assistantText == null || assistantText.isBlank()) ? "已完成操作。" : assistantText;
        chatMemory.add(sessionId, List.of(userMessage, new AssistantMessage(safeReply)));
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
