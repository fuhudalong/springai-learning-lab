package com.harness.core.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.harness.core.model.AgentEvent;
import com.harness.core.model.AgentRunResult;
import com.harness.core.model.HistoryEventType;
import com.harness.core.spi.HistoryStore;
import com.harness.core.model.llm.ResolvedModel;
import com.harness.core.model.RunStatus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.messages.AssistantMessage;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 单次运行的“记账员”（包级私有，每次 run 创建一个实例，零领域耦合）。
 *
 * <h3>它解决什么问题？</h3>
 * <ol>
 *   <li>把「写数据库 agent_history + 推前端 SSE 事件」收口成语义清晰的一句话调用；</li>
 *   <li><b>全步级精确记账</b>：每一步 LLM 推理结束后立即落库 {@link HistoryEventType#STEP_METRICS} 并推送 {@code step_metrics} SSE，
 *       并在终态汇总整轮真实累计 Token（含 Prompt Cache 命中）、模型耗时与工具耗时，彻底消灭多步任务 Token 漏记；</li>
 *   <li><b>结构性消灭终态丢失 Bug</b>：正常完成（{@link #complete}）、中途取消（{@link #cancel}）、异常崩溃（{@link #fail}）
 *       三种退出路径统一从这里走，确保数据库里不会留下永远卡在 {@code running} 的僵尸记录。</li>
 * </ol>
 */
final class RunJournal {

    private static final Logger log = LoggerFactory.getLogger(RunJournal.class);
    private static final ObjectMapper JSON = new ObjectMapper();

    private final HistoryStore historyStore;
    private final RunContext ctx;
    private final JournalMode mode;

    private long firstStepTtftMs = -1L;
    private long totalLlmLatencyMs = 0L;
    private long totalToolLatencyMs = 0L;
    private int totalPromptTokens = 0;
    private int totalCompletionTokens = 0;
    private int totalTokens = 0;
    private int totalCachedTokens = 0;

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

    /**
     * 记录并推送单步 LLM 推理精确指标（无论是否调用工具均落库，补齐多步任务全链路 Token 账本与瀑布流耗时）。
     */
    void recordStepMetrics(int step, ResolvedModel resolved, ModelStepStreamer.StepOutput out) {
        if (out == null) {
            return;
        }
        if (firstStepTtftMs < 0 && out.firstTokenMs() >= 0) {
            firstStepTtftMs = out.firstTokenMs();
        }
        totalLlmLatencyMs += Math.max(0L, out.llmLatencyMs());
        totalPromptTokens += Math.max(0, out.promptTokens());
        totalCompletionTokens += Math.max(0, out.completionTokens());
        int stepTotal = out.totalTokens() > 0 ? out.totalTokens() : (out.promptTokens() + out.completionTokens());
        totalTokens += Math.max(0, stepTotal);
        totalCachedTokens += Math.max(0, out.cachedTokens());

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("step", step);
        payload.put("modelName", resolved != null ? resolved.modelName() : "unknown");
        payload.put("firstTokenMs", out.firstTokenMs());
        payload.put("llmLatencyMs", out.llmLatencyMs());
        payload.put("promptTokens", out.promptTokens());
        payload.put("completionTokens", out.completionTokens());
        payload.put("totalTokens", stepTotal);
        payload.put("cachedTokens", out.cachedTokens());
        payload.put("hasToolCalls", out.hasToolCalls());
        payload.put("cumulativeTokens", totalTokens);

        if (isFullMode()) {
            historyStore.appendEvent(
                    ctx.sessionId(),
                    ctx.runId(),
                    RunStatus.RUNNING,
                    HistoryEventType.STEP_METRICS,
                    "step-" + step,
                    payload
            );
        }
        try {
            ctx.emit(AgentEvent.stepMetrics(step, ctx.maxSteps(), out.llmLatencyMs(), JSON.writeValueAsString(payload)));
        } catch (Exception ignored) {
            // 序列化指标失败不影响主循环
        }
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

    /** 记录并推送单个工具的执行结果 */
    void recordToolResult(
            int step,
            String toolName,
            String summary,
            long durationMs
    ) {
        totalToolLatencyMs += Math.max(0L, durationMs);
        if (isFullMode()) {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("step", step);
            payload.put("tool", toolName);
            payload.put("durationMs", durationMs);
            historyStore.appendEvent(
                    ctx.sessionId(), ctx.runId(), RunStatus.RUNNING, HistoryEventType.TOOL_RESULT, summary, payload
            );
        }
        ctx.emit(AgentEvent.toolResult(step, ctx.maxSteps(), toolName, summary, durationMs));
    }

    /** 终态 1：正常完成收尾（写入整轮真实累计 Token 与耗时，避免多步任务只记最后一步造成低估） */
    AgentRunResult complete(
            int step,
            ResolvedModel resolved,
            ModelStepStreamer.StepOutput out
    ) {
        String safeFinalText = out.finalReplyText();
        String modelName = resolved != null ? resolved.modelName() : "unknown";
        if (!isFullMode()) {
            return new AgentRunResult(safeFinalText, step, modelName);
        }

        int effectivePrompt = totalPromptTokens > 0 ? totalPromptTokens : out.promptTokens();
        int effectiveCompletion = totalCompletionTokens > 0 ? totalCompletionTokens : out.completionTokens();
        int effectiveTotal = totalTokens > 0 ? totalTokens : out.totalTokens();
        int effectiveCached = totalCachedTokens > 0 ? totalCachedTokens : out.cachedTokens();
        long effectiveLlmMs = totalLlmLatencyMs > 0 ? totalLlmLatencyMs : out.llmLatencyMs();
        long effectiveTtft = firstStepTtftMs >= 0 ? firstStepTtftMs : out.firstTokenMs();

        Map<String, Object> finalPayload = new LinkedHashMap<>();
        finalPayload.put("stepsUsed", step);
        finalPayload.put("endpointId", resolved != null ? resolved.endpointId() : "");
        finalPayload.put("modelName", modelName);
        finalPayload.put("firstTokenMs", effectiveTtft);
        finalPayload.put("llmLatencyMs", effectiveLlmMs);
        finalPayload.put("toolLatencyMs", totalToolLatencyMs);
        finalPayload.put("promptTokens", effectivePrompt);
        finalPayload.put("completionTokens", effectiveCompletion);
        finalPayload.put("totalTokens", effectiveTotal);
        finalPayload.put("cachedTokens", effectiveCached);

        long finalSeq = historyStore.appendEvent(
                ctx.sessionId(), ctx.runId(), RunStatus.COMPLETED, HistoryEventType.FINAL, safeFinalText, finalPayload
        );
        ctx.emit(AgentEvent.finalReply(finalSeq, step, ctx.maxSteps(), safeFinalText));
        return new AgentRunResult(safeFinalText, step, modelName);
    }

    /** 终态 2：用户断开或主动取消（写入 RunStatus.CANCELLED，不再留下悬空的 running 状态） */
    AgentRunResult cancel(int step, String phase, String modelName) {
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
        return new AgentRunResult(cancelNote, step, modelName != null ? modelName : "unknown");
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
