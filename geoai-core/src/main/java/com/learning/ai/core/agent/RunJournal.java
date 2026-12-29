package com.learning.ai.core.agent;

import com.learning.ai.core.model.AgentEvent;
import com.learning.ai.core.model.GeoAgentResponse;
import com.learning.ai.core.scene.ScenePatch;
import com.learning.ai.core.protocol.HistoryEventType;
import com.learning.ai.core.protocol.HistoryStore;
import com.learning.ai.core.protocol.ResolvedModel;
import com.learning.ai.core.protocol.RunStatus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.messages.AssistantMessage;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 单次运行的“记账员”（包级私有，每次 run 创建一个实例）。
 *
 * <h3>它解决什么问题？</h3>
 * <ol>
 *   <li>把原先在主循环里重复出现 5 次的「写数据库 agent_history + 推前端 SSE 事件」收口成语义清晰的一句话调用；</li>
 *   <li><b>结构性消灭终态丢失 Bug</b>：正常完成（{@link #complete}）、中途取消（{@link #cancel}）、异常崩溃（{@link #fail}）
 *       三种退出路径统一从这里走，确保数据库里不会留下永远卡在 {@code running} 的僵尸记录。</li>
 * </ol>
 */
final class RunJournal {

    private static final Logger log = LoggerFactory.getLogger(RunJournal.class);

    private final HistoryStore historyStore;
    private final RunContext ctx;
    private final JournalMode mode;

    RunJournal(HistoryStore historyStore, RunContext ctx, JournalMode mode) {
        this.historyStore = historyStore;
        this.ctx = ctx;
        this.mode = mode != null ? mode : JournalMode.FULL;
    }

    private boolean isFullMode() {
        return mode == JournalMode.FULL;
    }

    /** 通知前端：第 step 步开始 */
    void emitStepStart(int step) {
        ctx.emit(AgentEvent.stepStart(step, ctx.maxSteps()));
    }

    /** 记录并推送单步完整思考（isPreTool=true 表示紧接着要调工具，前端会清空正文草稿区） */
    void recordThinking(int step, String thought, long durationMs, boolean isPreTool) {
        if (thought == null || thought.isBlank()) {
            return;
        }
        String trimmed = thought.trim();
        if (isFullMode()) {
            historyStore.appendEvent(
                    ctx.sessionId(),
                    ctx.runId(),
                    RunStatus.RUNNING,
                    HistoryEventType.THINKING,
                    trimmed,
                    Map.of("step", step, "durationMs", durationMs)
            );
        }
        ctx.emit(AgentEvent.thinking(step, ctx.maxSteps(), trimmed, durationMs, isPreTool));
    }

    /** 记录并推送单个工具调用意图 */
    void recordToolCall(int step, AssistantMessage.ToolCall tc) {
        String args = tc.arguments() != null ? tc.arguments() : "";
        if (isFullMode()) {
            historyStore.appendEvent(
                    ctx.sessionId(),
                    ctx.runId(),
                    RunStatus.RUNNING,
                    HistoryEventType.TOOL_CALL,
                    tc.name(),
                    Map.of("step", step, "tool", tc.name(), "args", args)
            );
        }
        ctx.emit(AgentEvent.toolCall(step, ctx.maxSteps(), tc.name(), args));
    }

    /** 记录并推送单个工具的执行结果及其产生的场景变更补丁（每跑完 1 个工具立刻落库并推给前端渲染） */
    void recordToolResult(
            int step,
            String toolName,
            String summary,
            long durationMs,
            List<ScenePatch> deltaPatches
    ) {
        if (isFullMode()) {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("step", step);
            payload.put("tool", toolName);
            payload.put("durationMs", durationMs);
            historyStore.appendEvent(
                    ctx.sessionId(), ctx.runId(), RunStatus.RUNNING, HistoryEventType.TOOL_RESULT, summary, payload
            );
        }
        for (ScenePatch patch : deltaPatches) {
            historyStore.appendScenePatch(ctx.sessionId(), ctx.runId(), patch);
        }
        ctx.emit(AgentEvent.toolResult(step, ctx.maxSteps(), toolName, summary, durationMs, deltaPatches));
    }

    /** 终态 1：正常完成收尾（主智能体写 COMPLETED + 发 final；子智能体仅返回文本不覆盖主运行终态） */
    GeoAgentResponse complete(
            int step,
            ResolvedModel resolved,
            ModelStepStreamer.StepOutput out,
            List<ScenePatch> allPatches
    ) {
        String safeFinalText = out.finalReplyText();
        if (!isFullMode()) {
            return new GeoAgentResponse(safeFinalText, allPatches);
        }

        Map<String, Object> finalPayload = new LinkedHashMap<>();
        finalPayload.put("stepsUsed", step);
        finalPayload.put("endpointId", resolved.endpointId());
        finalPayload.put("modelName", resolved.modelName());
        finalPayload.put("firstTokenMs", out.firstTokenMs());
        finalPayload.put("llmLatencyMs", out.llmLatencyMs());
        finalPayload.put("promptTokens", out.promptTokens());
        finalPayload.put("completionTokens", out.completionTokens());
        finalPayload.put("totalTokens", out.totalTokens());

        long finalSeq = historyStore.appendEvent(
                ctx.sessionId(), ctx.runId(), RunStatus.COMPLETED, HistoryEventType.FINAL, safeFinalText, finalPayload
        );
        ctx.emit(AgentEvent.finalReply(finalSeq, step, ctx.maxSteps(), safeFinalText, allPatches));
        return new GeoAgentResponse(safeFinalText, allPatches);
    }

    /** 终态 2：用户断开或主动取消（写入 RunStatus.CANCELLED，不再留下悬空的 running 状态） */
    GeoAgentResponse cancel(int step, String phase, List<ScenePatch> patchesSoFar) {
        log.info("[Agent] session={} runId={} cancelled at step={} phase={}",
                ctx.sessionId(), ctx.runId(), step, phase);
        String cancelNote = "任务已取消。";
        if (isFullMode()) {
            historyStore.appendEvent(
                    ctx.sessionId(),
                    ctx.runId(),
                    RunStatus.CANCELLED,
                    HistoryEventType.FINAL,
                    cancelNote,
                    Map.of("step", step, "phase", phase)
            );
        }
        return new GeoAgentResponse(cancelNote, patchesSoFar);
    }

    /** 终态 3：未预期的运行时异常（写入 RunStatus.FAILED 后继续向上抛出，交由 Controller 通知前端） */
    void fail(int step, Throwable ex) {
        String errMsg = ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName();
        log.error("[Agent] session={} runId={} failed at step={}: {}",
                ctx.sessionId(), ctx.runId(), step, errMsg);
        if (isFullMode()) {
            historyStore.appendEvent(
                    ctx.sessionId(),
                    ctx.runId(),
                    RunStatus.FAILED,
                    HistoryEventType.FINAL,
                    "执行异常中止：" + errMsg,
                    Map.of("step", step, "error", errMsg)
            );
        }
    }
}
