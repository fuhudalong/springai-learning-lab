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
import com.learning.ai.core.tool.EntityPlotTools;
import com.learning.ai.core.tool.GlobeControlTools;
import com.learning.ai.core.tool.LayerTools;
import com.learning.ai.core.tool.MilitaryPlotTools;
import com.learning.ai.core.tool.PlanTools;
import com.learning.ai.core.tool.SceneActionRecorder;
import com.learning.ai.core.tool.Toolset;
import com.learning.ai.tool.GeocodeTools;
import com.learning.ai.tool.KnowledgeTools;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * GeoAI 主智能体（位于 host/agent/，只负责主角色 Prompt、加载场景与装配主工具集，然后驱动纯通用的 {@link AgentLoop}）。
 *
 * <p>与 {@link VisionInspectorTool}（子智能体）平级，共同复用 {@code core/agent/AgentLoop}，
 * 并通过 {@link Toolset} 统一完成重名校验、数量门禁（&gt;18 告警）与主/子工具子集裁剪。</p>
 */
@Component
public class MainGeoAgent {

    public static final int DEFAULT_MAX_STEPS = 6;

    private static final String MAIN_SYSTEM_PROMPT = """
            你是 GeoAI 三维地图智能体。
            1. 普通问答直接用简洁中文回复，不要调用工具。
            2. 涉及地图操作时，必须直接发起真实 Tool Call；严禁在正文里输出伪造的 JSON 或先写操作计划。
            3. 查地名坐标优先用 geocode 获取真实 WGS84 经纬度，不要凭记忆编造。
            4. 修改/删除已有要素用 manageEntity，管理图层（建层、显隐、透明度、删层、清层）用 manageLayer，优先使用下方【当前地球实时状态摘要】中的 id 或 layerId。
            5. 切换底图/暗黑滤镜/昼夜光照合并在一次 configureGlobe 调用中完成；移动或复位镜头用 setCamera（setCamera 不打点，如需打点请配合 addMarker 或 addMilitaryUnit）。
            6. 遇到 3 步以上的复杂空间任务时，可先调用 updatePlan 列出步骤并在推进时更新状态。
            7. 当用户 @ 指定了知识库、询问私有文档/历史战史，或要求按资料画地图态势图时，先调用 searchKnowledge 检索原文，再结合 geocode 与标绘工具作图；回答时标注引用文档名与章节，查不到就直说别编。
            8. 绘制军事态势图/多主题标绘时，先用 manageLayer(op="upsert") 按阵营或专题分图层（如 layer-red、layer-blue），再在标绘工具（drawAttackArrow/drawTacticalZone/addMilitaryUnit/addMarker 等）传入对应 layerId；红方用 red，蓝方用 blue。
            9. 工具执行完毕后，用简洁中文总结结果。
            """;

    private final AgentLoop agentLoop;
    private final HistoryStore historyStore;
    private final ContextProjector contextProjector;
    private final ModelProvider modelProvider;
    private final ClientToolDispatcher clientToolDispatcher;
    private final GeocodeTools geocodeTools;
    private final KnowledgeTools knowledgeTools;

    public MainGeoAgent(
            AgentLoop agentLoop,
            HistoryStore historyStore,
            ContextProjector contextProjector,
            ModelProvider modelProvider,
            ClientToolDispatcher clientToolDispatcher,
            GeocodeTools geocodeTools,
            KnowledgeTools knowledgeTools
    ) {
        this.agentLoop = agentLoop;
        this.historyStore = historyStore;
        this.contextProjector = contextProjector;
        this.modelProvider = modelProvider;
        this.clientToolDispatcher = clientToolDispatcher;
        this.geocodeTools = geocodeTools;
        this.knowledgeTools = knowledgeTools;
    }

    public GeoAgentResponse run(
            String sessionId,
            String runId,
            String userInput,
            int maxSteps,
            String modelEndpointId,
            String thinkingLevel,
            List<String> kbIds,
            BooleanSupplier isCancelled,
            Consumer<AgentEvent> eventSink
    ) {
        int safeMaxSteps = Math.max(1, Math.min(maxSteps, 12));

        // 1. 读取唯一历史真相与当前地球场景，记录本轮用户原始提问
        List<HistoryEntry> priorHistory = historyStore.loadHistory(sessionId);
        SceneState sceneState = historyStore.rebuildSceneState(sessionId);
        historyStore.appendEvent(sessionId, runId, RunStatus.RUNNING, HistoryEventType.USER_MESSAGE, userInput, Map.of());

        // 2. 组装全量工具池（图层管理 + 实体标绘 + 军标标绘 + 地球控制 + 进度清单 + 地理编码 + 知识库 + 双向工具 + 视觉质检子智能体）
        SceneActionRecorder recorder = new SceneActionRecorder(sceneState);
        List<Object> allTools = new ArrayList<>();
        allTools.add(new LayerTools(recorder));
        allTools.add(new EntityPlotTools(recorder));
        allTools.add(new MilitaryPlotTools(recorder));
        allTools.add(new GlobeControlTools(recorder));
        allTools.add(new PlanTools(eventSink));
        allTools.add(geocodeTools);
        allTools.add(knowledgeTools);

        VisionInspectorTool visionInspectorTool = null;
        if (clientToolDispatcher != null) {
            allTools.add(new ClientMapTools(
                    sessionId, runId, safeMaxSteps, isCancelled, eventSink, clientToolDispatcher, modelProvider
            ));
            visionInspectorTool = new VisionInspectorTool(
                    agentLoop,
                    contextProjector,
                    recorder,
                    sessionId,
                    runId,
                    isCancelled,
                    eventSink
            );
            allTools.add(visionInspectorTool);
        }

        // 统一经过 Toolset 校验重名与 >18 门禁，再按角色裁剪出主/子工具集
        Toolset toolset = Toolset.from(allTools);
        if (visionInspectorTool != null) {
            visionInspectorTool.bindToolset(toolset);
        }
        // 主智能体隐藏底层原子工具 inspectMapScreenshot，凡是看图/视觉质检统一走 delegateToVisionInspector 子智能体
        ToolCallback[] mainCallbacks = toolset.excluding(Set.of("inspectMapScreenshot"));

        // 3. 动静分离投影上下文：SystemMessage 保持 100% 纯静态吃满 KV Cache，地球状态与 @知识库随本轮 <turn_context> 动态注入
        String kbContextNote = knowledgeTools.buildKnowledgeContextNote(kbIds);
        AgentProfile profile = new AgentProfile(
                "main", ModelRole.SMART, MAIN_SYSTEM_PROMPT, safeMaxSteps, modelEndpointId, thinkingLevel
        );
        List<Message> initialMessages = contextProjector.project(
                profile.systemPrompt(), priorHistory, sceneState, kbContextNote, userInput
        );

        return agentLoop.execute(
                profile,
                sessionId,
                runId,
                initialMessages,
                mainCallbacks,
                recorder::drainPendingPatches,
                recorder::getPatches,
                JournalMode.FULL,
                isCancelled,
                eventSink
        );
    }
}
