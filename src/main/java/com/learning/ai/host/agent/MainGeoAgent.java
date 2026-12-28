package com.learning.ai.host.agent;

import com.learning.ai.core.agent.AgentLoop;
import com.learning.ai.core.agent.AgentProfile;
import com.learning.ai.core.agent.JournalMode;
import com.learning.ai.core.context.ContextProjector;
import com.learning.ai.core.model.AgentEvent;
import com.learning.ai.core.model.GeoAgentResponse;
import com.learning.ai.core.protocol.ClientToolDispatcher;
import com.learning.ai.core.protocol.HistoryEntry;
import com.learning.ai.core.protocol.HistoryEventType;
import com.learning.ai.core.protocol.HistoryStore;
import com.learning.ai.core.protocol.ModelProvider;
import com.learning.ai.core.protocol.ModelRole;
import com.learning.ai.core.protocol.RunStatus;
import com.learning.ai.core.scene.SceneState;
import com.learning.ai.core.tool.ClientMapTools;
import com.learning.ai.core.tool.GeoAgentTools;
import com.learning.ai.host.tool.GeocodeTools;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.support.ToolCallbacks;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * GeoAI 主智能体（位于 host/agent/，只负责主角色 Prompt、加载场景与装配主工具集，然后驱动纯通用的 {@link AgentLoop}）。
 *
 * <p>与 {@link VisionInspectorTool}（子智能体）平级，共同复用 {@code core/agent/AgentLoop}，
 * 不把任何业务提示词或工具名塞进循环引擎。</p>
 */
@Component
public class MainGeoAgent {

    public static final int DEFAULT_MAX_STEPS = 6;

    private static final String MAIN_SYSTEM_PROMPT = """
            你是 GeoAI 三维地图智能体。
            1. 普通问答直接用简洁中文回复，不要调用工具。
            2. 涉及地图操作时，必须直接发起真实 Tool Call；严禁在正文里输出伪造的 JSON 或先写操作计划。
            3. 查地名坐标优先用 geocode 获取真实 WGS84 经纬度，不要凭记忆编造。
            4. 修改或删除已有要素时，优先使用下方【当前地球实时状态摘要】中的 entityId。
            5. 工具执行完毕后，用简洁中文总结结果。
            """;

    private final AgentLoop agentLoop;
    private final HistoryStore historyStore;
    private final ContextProjector contextProjector;
    private final ModelProvider modelProvider;
    private final ClientToolDispatcher clientToolDispatcher;
    private final GeocodeTools geocodeTools;

    public MainGeoAgent(
            AgentLoop agentLoop,
            HistoryStore historyStore,
            ContextProjector contextProjector,
            ModelProvider modelProvider,
            ClientToolDispatcher clientToolDispatcher,
            GeocodeTools geocodeTools
    ) {
        this.agentLoop = agentLoop;
        this.historyStore = historyStore;
        this.contextProjector = contextProjector;
        this.modelProvider = modelProvider;
        this.clientToolDispatcher = clientToolDispatcher;
        this.geocodeTools = geocodeTools;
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

        // 1. 读取唯一历史真相与当前地球场景，记录本轮用户原始提问
        List<HistoryEntry> priorHistory = historyStore.loadHistory(sessionId);
        SceneState sceneState = historyStore.rebuildSceneState(sessionId);
        historyStore.appendEvent(sessionId, runId, RunStatus.RUNNING, HistoryEventType.USER_MESSAGE, userInput, Map.of());

        // 2. 组装主智能体的工具集（地图原语 + 地理编码 + 客户端双向工具 + 视觉质检子智能体）
        GeoAgentTools geoTools = new GeoAgentTools(sceneState);
        List<Object> allTools = new ArrayList<>();
        allTools.add(geoTools);
        allTools.add(geocodeTools);

        VisionInspectorTool visionInspectorTool = null;
        if (clientToolDispatcher != null) {
            allTools.add(new ClientMapTools(
                    sessionId, runId, safeMaxSteps, isCancelled, eventSink, clientToolDispatcher, modelProvider
            ));
            visionInspectorTool = new VisionInspectorTool(
                    agentLoop,
                    contextProjector,
                    sceneState,
                    geoTools,
                    sessionId,
                    runId,
                    isCancelled,
                    eventSink
            );
            allTools.add(visionInspectorTool);
        }

        ToolCallback[] allCallbacks = ToolCallbacks.from(allTools.toArray());
        if (visionInspectorTool != null) {
            visionInspectorTool.bindCandidateCallbacks(allCallbacks);
        }
        // 主智能体隐藏底层原子工具 inspectMapScreenshot，凡是看图/视觉质检统一走 delegateToVisionInspector 子智能体，
        // 避免主模型在两个功能重叠的看图工具之间纠结、跳过子智能体！
        ToolCallback[] mainCallbacks = Arrays.stream(allCallbacks)
                .filter(cb -> cb != null && cb.getToolDefinition() != null)
                .filter(cb -> !"inspectMapScreenshot".equals(cb.getToolDefinition().name()))
                .toArray(ToolCallback[]::new);

        // 3. 投影上下文并交给纯通用 AgentLoop 执行
        AgentProfile profile = new AgentProfile("main", ModelRole.SMART, MAIN_SYSTEM_PROMPT, safeMaxSteps);
        List<Message> initialMessages = contextProjector.project(
                profile.systemPrompt(), priorHistory, sceneState, userInput
        );

        return agentLoop.execute(
                profile,
                sessionId,
                runId,
                initialMessages,
                mainCallbacks,
                geoTools::drainPendingActions,
                geoTools::getActions,
                JournalMode.FULL,
                isCancelled,
                eventSink
        );
    }
}
