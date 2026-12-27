package com.learning.ai.core.agent;

import com.learning.ai.core.context.ContextProjector;
import com.learning.ai.core.model.AgentEvent;
import com.learning.ai.core.model.GeoAgentResponse;
import com.learning.ai.core.protocol.HistoryEntry;
import com.learning.ai.core.protocol.HistoryStore;
import com.learning.ai.core.protocol.ModelProvider;
import com.learning.ai.core.protocol.ModelRole;
import com.learning.ai.core.protocol.ResolvedModel;
import com.learning.ai.core.scene.SceneState;
import com.learning.ai.core.tool.GeoAgentTools;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.support.ToolCallbacks;
import org.springframework.ai.tool.ToolCallback;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * 显式 GeoAI Agent 核心循环引擎（纯 Java 总导演，对标 ba/core/runtime/loop.py）。
 *
 * <h3>职责分工（阅读地图）</h3>
 * <ul>
 *   <li>{@link GeoAgentEngine}（本类）：只负责最顶层的 {@code while (step < maxSteps)} 状态流转，像目录一样一眼读到底；</li>
 *   <li>{@link ModelStepStreamer}：负责单步流式调用大模型、分离思考过程与正文打字机输出、统计首字延迟与 Token；</li>
 *   <li>{@link ToolStepExecutor}：负责逐个执行工具调用、单工具异常自愈回传、4000 字超长输出截断；</li>
 *   <li>{@link RunJournal}：负责成对处理“写 agent_history 数据库 + 发 SSE 事件”，并统一收口三种终态（COMPLETED / CANCELLED / FAILED）。</li>
 * </ul>
 */
public class GeoAgentEngine {

    private static final Logger log = LoggerFactory.getLogger(GeoAgentEngine.class);

    public static final int DEFAULT_MAX_STEPS = 6;

    private static final String SYSTEM_PROMPT = """
            你是 GeoAI 三维地图智能体，能够自主思考并分步调用地图工具完成用户的空间任务。
            工作原则：
            1. 系统已在下方自动注入【当前地球实时状态摘要】（含 entityId、底图源、底图风格、环境与镜头），修改或删除已有要素时请优先使用其中的 entityId；必要时也可调用 getScene 重新确认。
            2. 如果只是普通问答、地理科普或闲聊，直接用简洁中文回答，不要调用任何工具。
            3. 如果涉及查看地点、标绘点/线/面、修改颜色/删除要素、算距离、切换底图瓦片/配色风格或昼夜氛围，请按需要依次调用相应工具：
               - 查询地名/景点/建筑的精确经纬度：优先调用 geocode 获取真实 WGS84 坐标，不要凭记忆瞎猜
               - 标记/飞往地点：flyTo / addMarker
               - 画线 / 画面 / 算距离：drawLine / drawPolygon / calculateDistanceKm
               - 精准改色、改名或删除单个要素：updateEntity / removeEntity（需传 entityId）
               - 更换底图数据源（高德影像/高德电子路网/OSM/Carto暗黑/ArcGIS卫星/天地图/自定义 XYZ 瓦片 URL）：switchBasemap
               - 改变底图滤镜配色（暗黑/夜景/蓝图/复古/默认）：updateBasemapStyle
               - 改变太阳光照、昼夜时间、大气雾效：setEnvironment
            4. 需要操作地图或查询坐标时，必须直接发起真实的 Tool Call（函数调用），严禁在普通文本回复中用 Markdown 代码块伪造工具参数 JSON 或伪造工具返回结果，也不要在调工具前先输出计划说明！每次工具调用参数必须是严格合法的双引号 JSON。
            5. 你的内部思考推理过程（thinking / reasoning）和最终回复，都请统一使用简洁中文输出。
            6. 全部工具执行完毕后，给用户一句清晰简洁的中文总结。
            """;

    private final ModelProvider modelProvider;
    private final HistoryStore historyStore;
    private final ContextProjector contextProjector;
    private final List<Object> externalTools;
    private final ModelStepStreamer stepStreamer;
    private final ToolStepExecutor toolExecutor;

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
        this.stepStreamer = new ModelStepStreamer();
        this.toolExecutor = new ToolStepExecutor(this.contextProjector);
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
        RunContext ctx = new RunContext(sessionId, runId, safeMaxSteps, isCancelled, eventSink);
        RunJournal journal = new RunJournal(historyStore, ctx);

        // 1. 加载唯一历史真相与当前地球场景，记录本轮用户提问
        List<HistoryEntry> priorHistory = historyStore.loadHistory(sessionId);
        SceneState sceneState = historyStore.rebuildSceneState(sessionId);
        journal.recordUserMessage(userInput);

        // 2. 组装本轮可用工具（每请求地图原语 + 宿主注入的外部工具）与初始上下文
        GeoAgentTools geoTools = new GeoAgentTools(sceneState);
        List<Object> allTools = new ArrayList<>();
        allTools.add(geoTools);
        allTools.addAll(externalTools);

        ToolCallback[] callbacks = ToolCallbacks.from(allTools.toArray());
        Map<String, ToolCallback> callbackMap = ToolStepExecutor.indexCallbacks(callbacks);
        ToolCallingChatOptions chatOptions = ToolCallingChatOptions.builder()
                .toolCallbacks(callbacks)
                .internalToolExecutionEnabled(false)
                .build();

        List<Message> initialMessages = contextProjector.project(SYSTEM_PROMPT, priorHistory, sceneState, userInput);
        ResolvedModel resolved = modelProvider.resolve(ModelRole.SMART);
        ChatModel chatModel = resolved.chatModel();
        log.info("[Agent] session={} runId={} endpoint={} ({}) historyCount={} sceneEntities={}",
                sessionId, runId, resolved.endpointId(), resolved.modelName(),
                priorHistory.size(), sceneState.getEntities().size());

        Prompt prompt = new Prompt(initialMessages, chatOptions);
        int step = 0;

        // 3. 显式主循环：取消检查 -> 流式调模型 -> 判断收尾还是调工具 -> 逐个执行工具 -> 进入下一步
        try {
            while (step < safeMaxSteps) {
                if (ctx.isCancelled()) {
                    return journal.cancel(step, "before_step", geoTools.getActions());
                }
                step++;
                boolean isFinalStep = (step == safeMaxSteps);
                journal.emitStepStart(step);

                Prompt requestPrompt = isFinalStep ? buildFinalWrapUpPrompt(prompt) : prompt;
                ModelStepStreamer.StepOutput out = stepStreamer.streamStep(chatModel, requestPrompt, step, ctx);
                if (ctx.isCancelled() || out.response() == null) {
                    return journal.cancel(step, "during_llm_stream", geoTools.getActions());
                }

                log.info("[Agent] session={} runId={} step={}/{} model={} firstTokenMs={} llmLatencyMs={} tokens(in={}, out={}, total={})",
                        sessionId, runId, step, safeMaxSteps, resolved.modelName(),
                        out.firstTokenMs(), out.llmLatencyMs(), out.promptTokens(), out.completionTokens(), out.totalTokens());

                // 停机出口：无需调用工具，或已达最大步数上限 -> 记录思考并完成收尾
                if (isFinalStep || !out.hasToolCalls()) {
                    journal.recordThinking(step, out.reasoningText(), out.llmLatencyMs(), false);
                    return journal.complete(step, resolved, out, geoTools.getActions());
                }

                // 继续行动：先记录调工具前的思考依据，再逐个执行工具调用
                journal.recordThinking(step, out.combinedThought(), out.llmLatencyMs(), true);
                if (ctx.isCancelled()) {
                    return journal.cancel(step, "before_tools", geoTools.getActions());
                }

                List<Message> nextHistory = toolExecutor.executeTools(
                        step, prompt, out.response(), callbackMap, geoTools, ctx, journal
                );
                if (ctx.isCancelled()) {
                    return journal.cancel(step, "during_tools", geoTools.getActions());
                }

                prompt = new Prompt(nextHistory, chatOptions);
            }
            throw new IllegalStateException("Unreachable: loop always returns when step == safeMaxSteps");
        } catch (RuntimeException ex) {
            // 若异常是由客户端关闭页面/SSE 断开触发的取消信号引起，应记为 CANCELLED 而非 FAILED
            if (ctx.isCancelled()) {
                return journal.cancel(step, "client_disconnected", geoTools.getActions());
            }
            journal.fail(step, ex);
            throw ex;
        }
    }

    /** 到达步数上限时：撤掉工具定义并追加收尾提示，强制模型用中文总结已完成操作 */
    private Prompt buildFinalWrapUpPrompt(Prompt currentPrompt) {
        List<Message> wrapUpMessages = new ArrayList<>(currentPrompt.getInstructions());
        wrapUpMessages.add(new UserMessage("已到达最大执行步数上限，请停止调用任何工具，直接用简洁中文总结当前已完成的操作与结果。"));
        ToolCallingChatOptions noToolOptions = ToolCallingChatOptions.builder()
                .internalToolExecutionEnabled(false)
                .build();
        return new Prompt(wrapUpMessages, noToolOptions);
    }
}
