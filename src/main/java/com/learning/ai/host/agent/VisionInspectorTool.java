package com.learning.ai.host.agent;

import com.learning.ai.core.agent.AgentLoop;
import com.learning.ai.core.agent.AgentProfile;
import com.learning.ai.core.agent.JournalMode;
import com.learning.ai.core.context.ContextProjector;
import com.learning.ai.core.model.AgentEvent;
import com.learning.ai.core.model.GeoAgentResponse;
import com.learning.ai.core.protocol.ModelRole;
import com.learning.ai.core.scene.SceneState;
import com.learning.ai.core.tool.GeoAgentTools;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;

import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * 视觉构图质检子智能体工具（位于 host/agent/，对标 D:\lingshuo\ba 的 host/tool_host/fork.py）。
 *
 * <h3>设计要点</h3>
 * <ul>
 *   <li><b>高内聚</b>：自己持有自己的 {@code VISION_INSPECTOR_PROMPT}、{@code MAX_STEPS} 与工具白名单，不污染循环引擎；</li>
 *   <li><b>平级复用</b>：与 {@link MainGeoAgent} 一样直接调用纯通用的 {@link AgentLoop#execute}；</li>
 *   <li><b>严格隔离</b>：独立空历史（{@code List.of()}）+ {@link JournalMode#ACTIONS_ONLY} + 裁剪工具子集（剔除自己防套娃）。</li>
 * </ul>
 */
public class VisionInspectorTool {

    private static final Logger log = LoggerFactory.getLogger(VisionInspectorTool.class);

    public static final String TOOL_NAME = "delegateToVisionInspector";
    private static final int MAX_STEPS = 4;

    private static final String VISION_INSPECTOR_PROMPT = """
            你是 GeoAI 视觉构图质检子智能体，负责自主验收并调优当前三维地球画面。
            工作流：
            1. 先调用 inspectMapScreenshot 查看当前真实画面（必要时配合 inspectLiveCamera 确认镜头姿态）。
            2. 若画面存在截断、太远、太近、遮挡或氛围不当，直接调用 flyTo / updateBasemapStyle / setEnvironment 调整。
            3. 调整后可再调用一次 inspectMapScreenshot 确认已清晰合理。
            4. 确认完毕后立即停止调用工具，用不超过 120 字的简洁中文输出最终验收结论（改了什么、效果如何）。
            """;

    /** 最小权限工具子集（严禁包含 delegateToVisionInspector 自己，防止无限套娃） */
    public static final Set<String> ALLOWED_CHILD_TOOLS = Set.of(
            "inspectLiveCamera",
            "inspectMapScreenshot",
            "flyTo",
            "updateBasemapStyle",
            "setEnvironment"
    );

    private final AgentLoop agentLoop;
    private final ContextProjector contextProjector;
    private final SceneState sceneState;
    private final GeoAgentTools sharedGeoTools;
    private final String sessionId;
    private final String runId;
    private final BooleanSupplier isCancelled;
    private final Consumer<AgentEvent> eventSink;
    private ToolCallback[] childCallbacks = new ToolCallback[0];

    public VisionInspectorTool(
            AgentLoop agentLoop,
            ContextProjector contextProjector,
            SceneState sceneState,
            GeoAgentTools sharedGeoTools,
            String sessionId,
            String runId,
            BooleanSupplier isCancelled,
            Consumer<AgentEvent> eventSink
    ) {
        this.agentLoop = agentLoop;
        this.contextProjector = contextProjector;
        this.sceneState = sceneState;
        this.sharedGeoTools = sharedGeoTools;
        this.sessionId = sessionId;
        this.runId = runId;
        this.isCancelled = isCancelled;
        this.eventSink = eventSink;
    }

    /** 从主智能体全量工具中裁剪出子智能体允许使用的最小权限子集 */
    public void bindCandidateCallbacks(ToolCallback[] allCallbacks) {
        if (allCallbacks == null) {
            this.childCallbacks = new ToolCallback[0];
            return;
        }
        this.childCallbacks = Arrays.stream(allCallbacks)
                .filter(cb -> cb != null && cb.getToolDefinition() != null)
                .filter(cb -> ALLOWED_CHILD_TOOLS.contains(cb.getToolDefinition().name()))
                .filter(cb -> !TOOL_NAME.equals(cb.getToolDefinition().name()))
                .toArray(ToolCallback[]::new);
    }

    @Tool(name = TOOL_NAME, description = "委派【视觉构图质检子智能体】自主检查并修正当前三维地球画面：它会在独立上下文中循环执行“截图看图 → 发现构图/遮挡/视角问题 → 自动调整相机或氛围 → 再次截图确认”，最终返回精简验收报告。适合复杂标绘、跨城连线完成后或用户要求自动检查调优画面时调用。")
    public String delegateToVisionInspector(
            @ToolParam(description = "交给子智能体的画面验收与调优目标，例如“检查北京到上海连线与标签是否完整清晰，若被截断或太远就自动调整相机视角并确认”") String goal
    ) {
        if (isCancelled != null && isCancelled.getAsBoolean()) {
            return "任务已取消，未启动视觉质检子智能体。";
        }
        String safeGoal = (goal == null || goal.isBlank())
                ? "检查当前地球画面标绘与视角构图，如有遮挡、截断或视角不当请自动调整并确认清晰。"
                : goal.trim();

        AgentProfile profile = new AgentProfile("vision-inspector", ModelRole.SMART, VISION_INSPECTOR_PROMPT, MAX_STEPS);
        List<Message> isolatedMessages = contextProjector.project(
                profile.systemPrompt(), List.of(), sceneState, safeGoal
        );

        log.info("[Subagent:{}] session={} runId={} start goal={}", profile.name(), sessionId, runId, safeGoal);
        GeoAgentResponse resp = agentLoop.execute(
                profile,
                sessionId,
                runId,
                isolatedMessages,
                childCallbacks,
                sharedGeoTools::drainPendingActions,
                sharedGeoTools::getActions,
                JournalMode.ACTIONS_ONLY,
                isCancelled,
                eventSink
        );
        log.info("[Subagent:{}] session={} runId={} done replyLen={}",
                profile.name(), sessionId, runId, resp.reply() != null ? resp.reply().length() : 0);
        return resp.reply();
    }
}
