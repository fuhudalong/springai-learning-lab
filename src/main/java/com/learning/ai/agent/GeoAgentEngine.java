package com.learning.ai.agent;

import com.learning.ai.llm.ModelRole;
import com.learning.ai.llm.ModelRouter;
import com.learning.ai.model.AgentEvent;
import com.learning.ai.model.GeoAgentResponse;
import com.learning.ai.model.MapAction;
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
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * 显式 GeoAI Agent 核心循环引擎（对标 ba-lite 设计思想：核心循环不依赖 HTTP / SSE / UI）。
 *
 * 为什么要把控制权从 Spring AI 内置 .tools(...) 拿回自己手里？
 * 1. 使用 Spring AI 官方支持的“用户可控工具执行模式”：internalToolExecutionEnabled(false)；
 * 2. 底座依然复用 Spring AI 的 ChatModel + ToolCallingManager + @Tool（不重复造轮子）；
 * 3. 循环体由我们自己掌控：可实时向外发射每一步事件、可硬限制 maxSteps、
 *    后续加 Token 预算熔断 / 高危工具人工确认 / 取消信号 / 脱敏审计都只需挂在这一处。
 */
@Component
public class GeoAgentEngine {

    private static final Logger log = LoggerFactory.getLogger(GeoAgentEngine.class);

    public static final int DEFAULT_MAX_STEPS = 6;

    private static final String SYSTEM_PROMPT = """
            你是一个三维 GIS（CesiumJS）多工具智能助手。
            你拥有一组地图操作与空间计算工具，可以根据用户需求**自主决定不调用、调用 1 次或连续调用多个工具**：
            1. 用户要求去某地、标多个点、两点连线、清空或复位视角时，直接调用对应工具完成每一步操作。
            2. 涉及“计算两点距离”时，必须调用 calculateDistanceKm 工具拿到精确结果，不要心算猜测。
            3. 如果用户要求画跨城连线并看清全貌，可以先 addMarker 标起点和终点，再 drawLine 连线，最后 flyTo 到两地中点（跨省约 1500000~2500000 米，同城约 15000~50000 米）。
            4. 所有坐标请使用 WGS84 经纬度。如果只是普通聊天或问答，可以不调用任何工具直接回复。
            5. 当用户想调整地图配色/氛围/画区域时，使用 updateBasemapStyle、setEnvironment、drawPolygon 工具完成。
            6. 工具执行完毕后，用简洁清晰的中文总结你执行了哪些操作以及计算结果。
            """;

    private final ModelRouter modelRouter;
    private final ChatMemory chatMemory;
    private final ToolCallingManager toolCallingManager;

    public GeoAgentEngine(ModelRouter modelRouter, ChatMemory chatMemory) {
        this.modelRouter = modelRouter;
        this.chatMemory = chatMemory;
        this.toolCallingManager = ToolCallingManager.builder().build();
    }

    /**
     * 运行一次完整的多步 Agent 循环。
     *
     * @param sessionId 会话 ID（从 ChatMemory 读写本会话历史）
     * @param userInput 用户本次输入
     * @param maxSteps  硬性最大循环步数（防止模型死循环烧光 Token）
     * @param eventSink 事件回调（Web 层可接 SSE 推送；CLI/单测可直接打印或收集）
     */
    public GeoAgentResponse run(
            String sessionId,
            String userInput,
            int maxSteps,
            Consumer<AgentEvent> eventSink
    ) {
        return run(sessionId, userInput, maxSteps, () -> false, eventSink);
    }

    public GeoAgentResponse run(
            String sessionId,
            String userInput,
            int maxSteps,
            BooleanSupplier isCancelled,
            Consumer<AgentEvent> eventSink
    ) {
        int safeMaxSteps = (maxSteps > 0) ? maxSteps : DEFAULT_MAX_STEPS;

        // 每请求创建一个独立的工具实例，收集本次产生的 MapAction，天然线程安全
        GeoAgentTools tools = new GeoAgentTools();

        ToolCallingChatOptions chatOptions = ToolCallingChatOptions.builder()
                .toolCallbacks(ToolCallbacks.from(tools))
                // 关键开关：关闭 Spring AI 自动执行工具，把循环控制权交还给下面的 while 循环
                .internalToolExecutionEnabled(false)
                .build();

        // 1. 组装初始上下文：System Prompt + 会话历史 + 当前用户输入
        List<Message> messages = new ArrayList<>();
        messages.add(new SystemMessage(SYSTEM_PROMPT));
        List<Message> history = chatMemory.get(sessionId);
        if (history != null && !history.isEmpty()) {
            messages.addAll(history);
        }
        UserMessage currentUserMessage = new UserMessage(userInput);
        messages.add(currentUserMessage);

        // 按角色从 ModelRouter 动态解析当前生效的模型（在前端「模型」Tab 切换默认模型后立即生效）
        ModelRouter.ResolvedModel resolved = modelRouter.resolve(ModelRole.SMART);
        ChatModel chatModel = resolved.chatModel();
        log.info("[Agent] session={} using endpoint={} ({})", sessionId, resolved.endpointId(), resolved.modelName());

        Prompt prompt = new Prompt(messages, chatOptions);

        int step = 0;
        while (step < safeMaxSteps) {
            if (isCancelled.getAsBoolean()) {
                log.info("[Agent] session={} run cancelled before step {}", sessionId, step + 1);
                return new GeoAgentResponse("任务已取消。", tools.getActions());
            }
            step++;
            boolean isFinalStep = (step == safeMaxSteps);
            emit(eventSink, AgentEvent.stepStart(step, safeMaxSteps));
            log.debug("[Agent] session={} step={}/{} finalStep={} calling ChatModel...",
                    sessionId, step, safeMaxSteps, isFinalStep);

            // 2. 如果是最后一步，移除可用工具并软提醒模型收尾总结，防止硬截断导致白跑
            Prompt requestPrompt = prompt;
            if (isFinalStep) {
                List<Message> wrapUpMessages = new ArrayList<>(prompt.getInstructions());
                wrapUpMessages.add(new UserMessage("已到达最大执行步数上限，请停止调用任何工具，直接用简洁中文总结当前已完成的操作与结果。"));
                ToolCallingChatOptions noToolOptions = ToolCallingChatOptions.builder()
                        .internalToolExecutionEnabled(false)
                        .build();
                requestPrompt = new Prompt(wrapUpMessages, noToolOptions);
            }

            // 调用大模型（只走这一步，不会自动跑工具）
            ChatResponse chatResponse = chatModel.call(requestPrompt);

            // 3. 停机判定：如果模型不再请求调用工具（或已是强制收尾的最后一步），结束循环
            if (isFinalStep || !chatResponse.hasToolCalls()) {
                String finalText = extractAssistantText(chatResponse);
                // 只把“用户提问 + 最终回答”写回长期会话记忆，避免中间工具草稿污染后续轮次注意力
                saveTurn(sessionId, currentUserMessage, finalText);

                List<MapAction> allActions = tools.getActions();
                emit(eventSink, AgentEvent.finalReply(step, safeMaxSteps, finalText, allActions));
                return new GeoAgentResponse(finalText, allActions);
            }

            // 4. 模型请求了工具调用：逐条发出 tool_call 事件，方便前端实时展示
            AssistantMessage assistantMessage = chatResponse.getResult().getOutput();
            List<AssistantMessage.ToolCall> toolCalls = assistantMessage.getToolCalls();
            for (AssistantMessage.ToolCall tc : toolCalls) {
                emit(eventSink, AgentEvent.toolCall(step, safeMaxSteps, tc.name(), tc.arguments()));
            }

            // 5. 执行本轮工具调用，记录耗时与新产生的 MapAction
            if (isCancelled.getAsBoolean()) {
                log.info("[Agent] session={} run cancelled before tool execution at step {}", sessionId, step);
                return new GeoAgentResponse("任务已取消。", tools.getActions());
            }
            int prevActionCount = tools.getActions().size();
            long startNs = System.nanoTime();
            ToolExecutionResult executionResult = toolCallingManager.executeToolCalls(prompt, chatResponse);
            long durationMs = (System.nanoTime() - startNs) / 1_000_000L;

            List<MapAction> currentActions = tools.getActions();
            // 【P2 并发安全坑】旧写法直接返回 subList 活视图，如果 SSE 异步缓冲序列化时原 list 发生变化，可能抛 ConcurrentModificationException：
            // List<MapAction> newActions = currentActions.subList(prevActionCount, currentActions.size());
            // 改法：立刻拷贝成不可变快照 List.copyOf(...)
            List<MapAction> newActions = List.copyOf(currentActions.subList(prevActionCount, currentActions.size()));

            // 从 ToolExecutionResult 返回的会话历史中提取最新一条 ToolResponseMessage 作为结果摘要
            String toolSummary = extractLatestToolResponseSummary(executionResult.conversationHistory());
            String toolLabel = toolCalls.size() == 1 ? toolCalls.get(0).name() : toolCalls.size() + " 个工具";
            emit(eventSink, AgentEvent.toolResult(step, safeMaxSteps, toolLabel, toolSummary, durationMs, newActions));

            // 6. 用包含工具调用与工具结果的新历史替换 prompt，进入下一轮思考
            prompt = new Prompt(executionResult.conversationHistory(), chatOptions);
        }

        // 达到最大步数兜底退出，绝不无限循环
        String fallbackReply = "已达到最大思考步数上限（" + safeMaxSteps + " 步），已保留当前已执行的地图操作。";
        saveTurn(sessionId, currentUserMessage, fallbackReply);
        List<MapAction> allActions = tools.getActions();
        emit(eventSink, AgentEvent.finalReply(safeMaxSteps, safeMaxSteps, fallbackReply, allActions));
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
