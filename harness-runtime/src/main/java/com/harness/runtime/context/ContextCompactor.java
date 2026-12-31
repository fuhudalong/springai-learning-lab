package com.harness.runtime.context;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.harness.core.agent.ThinkTagSplitter;
import com.harness.core.context.CompactionModels.CompactionOutcome;
import com.harness.core.context.CompactionModels.CompactionPlan;
import com.harness.core.context.CompactionModels.TurnExcerpt;
import com.harness.core.context.CompactionPlanner;
import com.harness.core.model.AgentEvent;
import com.harness.core.model.HistoryEntry;
import com.harness.core.model.HistoryEventType;
import com.harness.core.model.RunStatus;
import com.harness.core.model.llm.ModelRole;
import com.harness.core.model.llm.ResolvedModel;
import com.harness.core.spi.HistoryStore;
import com.harness.core.spi.ModelProvider;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * 宿主层上下文自动/手动压缩执行器（策略与提示词归属 runtime，由 {@code HarnessCoreConfig} 显式装配 @Bean）。
 *
 * <h3>核心设计（对标 ba sessions/compaction）</h3>
 * <ol>
 *   <li><b>低成本模型路由</b>：优先调用 {@link ModelRole#FAST} 端点完成归纳摘要（若未配置自动借用 SMART）；</li>
 *   <li><b>增量合并摘要</b>：若历史上已做过压缩，将旧摘要与本批待归档轮次合并为一份连贯、紧凑的结构化记忆（≤ 1200 字）；</li>
 *   <li><b>事件溯源无损落库</b>：以 {@link HistoryEventType#COMPACTION} 写入线性事件流并同步更新 {@code chat_session.summary}，
 *       不删除任何原始事件，线性撤回到压缩点之前可 100% 无损恢复原始对话；</li>
 *   <li><b>失败安全降级</b>：自动压缩若遇上游限流/超时，记录告警并放行原请求，绝不阻断主对话流程。</li>
 * </ol>
 */
public class ContextCompactor {

    private static final Logger log = LoggerFactory.getLogger(ContextCompactor.class);
    private static final ObjectMapper JSON = new ObjectMapper();

    private static final int MAX_SUMMARY_CHARS = 3_500;
    private static final int MAX_TURN_INPUT_CHARS = 2_000;

    private static final String COMPACTION_SYSTEM_PROMPT = """
            你是精准的对话上下文压缩器。你的唯一职责是将历史对话压缩成一份紧凑、高保真的结构化记忆摘要，
            供后续多轮 Agent 对话继续使用。
            请严格遵守以下要求：
            1. 必须保留：用户的核心目标与约束条件、已经确认的事实/参数/决策、工具执行产生的关键路径/ID/结论、尚未完成的待办或注意事项；
            2. 必须剔除：客套寒暄、重复的中间试错过程、已被推翻的旧方案；
            3. 使用简洁中文 Markdown 输出，固定包含以下 4 个小节（某小节无内容写“无”）：
               ## 核心目标与约束
               ## 已确认的事实与决策
               ## 关键产物与工具结果
               ## 待办与注意事项
            4. 总字数控制在 600~1200 字以内，严禁编造对话中未出现的信息。
            """;

    private final ModelProvider modelProvider;
    private final HistoryStore historyStore;
    private final CompactionPlanner compactionPlanner;

    public ContextCompactor(
            ModelProvider modelProvider,
            HistoryStore historyStore,
            CompactionPlanner compactionPlanner
    ) {
        this.modelProvider = modelProvider;
        this.historyStore = historyStore;
        this.compactionPlanner = compactionPlanner != null ? compactionPlanner : new CompactionPlanner();
    }

    /**
     * 自动水位检查并在超阈值时执行压缩（用于 AgentOrchestrator 每轮启动前）。
     */
    public CompactionOutcome compactIfNeeded(
            String sessionId,
            String runId,
            List<HistoryEntry> historyEntries,
            int triggerTokens,
            int keepRecentTurns,
            Consumer<AgentEvent> eventSink
    ) {
        CompactionPlan plan = compactionPlanner.planAutoCompaction(historyEntries, triggerTokens, keepRecentTurns);
        if (!plan.needed()) {
            return CompactionOutcome.skipped("auto", "未达到自动压缩水位", plan.estimatedTokensBefore());
        }
        return executeCompaction(sessionId, runId, historyEntries, plan, "auto", eventSink);
    }

    /**
     * 手动按需压缩（用于前端「立即压缩上下文」按钮或运维 API）。
     */
    public CompactionOutcome compactManually(
            String sessionId,
            String runId,
            List<HistoryEntry> historyEntries,
            int keepRecentTurns,
            Consumer<AgentEvent> eventSink
    ) {
        CompactionPlan plan = compactionPlanner.planManualCompaction(historyEntries, keepRecentTurns);
        if (!plan.needed()) {
            return CompactionOutcome.skipped(
                    "manual",
                    "当前未压缩轮次不足（共 " + plan.uncompactedTurns() + " 轮，需多于保留轮次 " + Math.max(1, keepRecentTurns) + " 轮才可压缩）",
                    plan.estimatedTokensBefore()
            );
        }
        return executeCompaction(sessionId, runId, historyEntries, plan, "manual", eventSink);
    }

    private CompactionOutcome executeCompaction(
            String sessionId,
            String runId,
            List<HistoryEntry> historyEntries,
            CompactionPlan plan,
            String trigger,
            Consumer<AgentEvent> eventSink
    ) {
        long startNs = System.nanoTime();
        String modelName = "unknown";
        try {
            ResolvedModel model = modelProvider.resolve(ModelRole.FAST);
            modelName = model.modelName();

            String userPayload = buildCompactionUserInput(plan);
            ChatResponse response = model.chatModel().call(new Prompt(List.of(
                    new SystemMessage(COMPACTION_SYSTEM_PROMPT),
                    new UserMessage(userPayload)
            )));

            String rawText = (response != null && response.getResult() != null
                    && response.getResult().getOutput() != null
                    && response.getResult().getOutput().getText() != null)
                    ? response.getResult().getOutput().getText()
                    : "";
            // 剥离推理模型（如回退到 Qwen3 / DeepSeek-R1）可能混入正文的 <think>...</think>，防止思考草稿污染持久化摘要
            String rawSummary = ThinkTagSplitter.stripThinkTags(rawText);
            if (rawSummary.isEmpty()) {
                return CompactionOutcome.skipped(trigger, "压缩模型返回空摘要，已跳过", plan.estimatedTokensBefore());
            }

            String summary = rawSummary.length() > MAX_SUMMARY_CHARS
                    ? rawSummary.substring(0, MAX_SUMMARY_CHARS) + "\n...[摘要已截断]"
                    : rawSummary;

            int afterTokens = compactionPlanner.estimateTokensAfterCompaction(
                    historyEntries, plan.compactUpToSeq(), summary
            );
            int savedTokens = Math.max(0, plan.estimatedTokensBefore() - afterTokens);

            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("compactedUpToSeq", plan.compactUpToSeq());
            payload.put("compactedTurns", plan.turnsToCompact().size());
            payload.put("keptRecentTurns", plan.keptRecentTurns());
            payload.put("beforeTokens", plan.estimatedTokensBefore());
            payload.put("afterTokens", afterTokens);
            payload.put("savedTokens", savedTokens);
            payload.put("modelName", modelName);
            payload.put("trigger", trigger);
            payload.put("durationMs", (System.nanoTime() - startNs) / 1_000_000L);

            long seq = historyStore.appendEvent(
                    sessionId,
                    runId,
                    RunStatus.COMPLETED,
                    HistoryEventType.COMPACTION,
                    summary,
                    payload
            );
            historyStore.updateSummary(sessionId, summary);

            if (eventSink != null) {
                try {
                    eventSink.accept(AgentEvent.compaction(seq, JSON.writeValueAsString(payload), summary));
                } catch (Exception ignored) {
                    // SSE 推送失败不影响落库结果
                }
            }

            log.info("[Compaction] session={} trigger={} model={} compactedTurns={} upToSeq={} tokens({} -> {}, saved={})",
                    sessionId, trigger, modelName, plan.turnsToCompact().size(), plan.compactUpToSeq(),
                    plan.estimatedTokensBefore(), afterTokens, savedTokens);

            return new CompactionOutcome(
                    true,
                    seq,
                    plan.compactUpToSeq(),
                    plan.turnsToCompact().size(),
                    plan.keptRecentTurns(),
                    plan.estimatedTokensBefore(),
                    afterTokens,
                    savedTokens,
                    modelName,
                    trigger,
                    summary,
                    "已将 " + plan.turnsToCompact().size() + " 轮历史对话压缩为结构化摘要，节省约 " + savedTokens + " tokens。"
            );
        } catch (Exception ex) {
            String errMsg = ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName();
            log.warn("[Compaction] session={} trigger={} model={} 压缩失败，安全降级放行: {}",
                    sessionId, trigger, modelName, errMsg);
            return CompactionOutcome.skipped(trigger, "压缩调用失败（" + errMsg + "），已保留原有裁剪策略", plan.estimatedTokensBefore());
        }
    }

    private static String buildCompactionUserInput(CompactionPlan plan) {
        StringBuilder sb = new StringBuilder();
        if (plan.priorSummary() != null && !plan.priorSummary().isBlank()) {
            sb.append("【已有前期压缩摘要（请将其中的有效信息融合到新摘要中）】\n")
                    .append(plan.priorSummary().trim())
                    .append("\n\n");
        }
        sb.append("【本次需要归档压缩的 ").append(plan.turnsToCompact().size()).append(" 轮对话】\n");
        for (int i = 0; i < plan.turnsToCompact().size(); i++) {
            TurnExcerpt t = plan.turnsToCompact().get(i);
            sb.append("--- 第 ").append(i + 1).append(" 轮 (seq ")
                    .append(t.startSeq()).append("~").append(t.endSeq()).append(") ---\n");
            sb.append("用户：").append(clip(t.userText(), MAX_TURN_INPUT_CHARS)).append("\n");
            sb.append("助手：").append(clip(t.assistantText(), MAX_TURN_INPUT_CHARS)).append("\n\n");
        }
        sb.append("请输出合并后的最新结构化摘要：");
        return sb.toString();
    }

    private static String clip(String text, int maxChars) {
        if (text == null || text.length() <= maxChars) {
            return text == null ? "" : text;
        }
        return text.substring(0, maxChars) + "...[已省略 " + (text.length() - maxChars) + " 字符]";
    }
}
