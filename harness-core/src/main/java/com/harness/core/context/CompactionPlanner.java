package com.harness.core.context;

import com.harness.core.context.CompactionModels.CompactionPlan;
import com.harness.core.context.CompactionModels.ContextUsageSnapshot;
import com.harness.core.context.CompactionModels.TurnExcerpt;
import com.harness.core.context.HistoryTurnParser.CompactionAnchor;
import com.harness.core.context.HistoryTurnParser.ProjectedTurn;
import com.harness.core.model.HistoryEntry;

import java.util.ArrayList;
import java.util.List;

/**
 * 纯函数式上下文水位统计与压缩规划器（零 Spring / 零模型调用 / 零 IO）。
 *
 * <p>单一职责：复用同包 {@link HistoryTurnParser} 的统一口径，负责：
 * <ol>
 *   <li>统计当前会话活跃历史 Token 水位（供前端水位条展示）；</li>
 *   <li>生成自动/手动压缩计划（确定要归档哪些轮次与 {@code compactUpToSeq} 锚点）；</li>
 *   <li>按与水位统计 100% 一致的口径估算压缩完成后的活跃 Token 数。</li>
 * </ol>
 */
public class CompactionPlanner {

    private final int maxHistoryTokens;

    public CompactionPlanner() {
        this(ContextProjector.DEFAULT_MAX_HISTORY_TOKENS);
    }

    public CompactionPlanner(int maxHistoryTokens) {
        this.maxHistoryTokens = Math.max(400, maxHistoryTokens);
    }

    /** 统计当前会话的上下文水位与压缩状态（供前端水位条与调试观测使用） */
    public ContextUsageSnapshot inspectUsage(List<HistoryEntry> historyEntries, int compactionTriggerTokens) {
        CompactionAnchor anchor = HistoryTurnParser.findLatestCompaction(historyEntries);
        List<ProjectedTurn> allClean = HistoryTurnParser.extractCleanTurns(historyEntries, 0L);
        long afterSeq = anchor != null ? anchor.compactedUpToSeq() : 0L;
        List<ProjectedTurn> activeTurns = HistoryTurnParser.extractCleanTurns(historyEntries, afterSeq);
        int estimatedTokens = HistoryTurnParser.estimateActiveHistoryTokens(anchor, activeTurns);
        return new ContextUsageSnapshot(
                allClean.size(),
                activeTurns.size(),
                estimatedTokens,
                maxHistoryTokens,
                Math.max(400, compactionTriggerTokens),
                anchor != null,
                anchor != null ? anchor.eventSeq() : null,
                anchor != null ? anchor.summary() : null
        );
    }

    /** 自动压缩判定：未压缩 Token 达高水位且轮次多于保留轮次时生成压缩计划 */
    public CompactionPlan planAutoCompaction(
            List<HistoryEntry> historyEntries,
            int triggerTokens,
            int keepRecentTurns
    ) {
        return planCompaction(historyEntries, Math.max(400, triggerTokens), keepRecentTurns, true);
    }

    /** 手动压缩判定：只要未压缩轮次多于保留轮次即生成压缩计划 */
    public CompactionPlan planManualCompaction(List<HistoryEntry> historyEntries, int keepRecentTurns) {
        return planCompaction(historyEntries, 0, keepRecentTurns, false);
    }

    /** 按与 {@link #inspectUsage} 100% 一致的口径估算本次压缩完成后的活跃 Token 数 */
    public int estimateTokensAfterCompaction(
            List<HistoryEntry> historyEntries,
            long compactedUpToSeq,
            String newSummary
    ) {
        String safeSummary = newSummary != null ? newSummary.trim() : "";
        CompactionAnchor virtualAnchor = safeSummary.isEmpty()
                ? null
                : new CompactionAnchor(compactedUpToSeq, compactedUpToSeq, safeSummary);
        List<ProjectedTurn> remainingTurns = HistoryTurnParser.extractCleanTurns(historyEntries, compactedUpToSeq);
        return HistoryTurnParser.estimateActiveHistoryTokens(virtualAnchor, remainingTurns);
    }

    private CompactionPlan planCompaction(
            List<HistoryEntry> historyEntries,
            int minTriggerTokens,
            int keepRecentTurns,
            boolean checkThreshold
    ) {
        int safeKeep = Math.max(1, keepRecentTurns);
        CompactionAnchor anchor = HistoryTurnParser.findLatestCompaction(historyEntries);
        long afterSeq = anchor != null ? anchor.compactedUpToSeq() : 0L;
        List<ProjectedTurn> activeTurns = HistoryTurnParser.extractCleanTurns(historyEntries, afterSeq);
        int estimatedTokens = HistoryTurnParser.estimateActiveHistoryTokens(anchor, activeTurns);

        if (activeTurns.size() <= safeKeep || (checkThreshold && estimatedTokens < minTriggerTokens)) {
            return CompactionPlan.notNeeded(activeTurns.size(), estimatedTokens);
        }

        int splitIdx = activeTurns.size() - safeKeep;
        List<TurnExcerpt> toCompact = new ArrayList<>(splitIdx);
        long compactUpToSeq = afterSeq;
        for (int i = 0; i < splitIdx; i++) {
            ProjectedTurn t = activeTurns.get(i);
            toCompact.add(new TurnExcerpt(t.startSeq, t.endSeq, t.userText, t.renderAssistantText(true)));
            compactUpToSeq = Math.max(compactUpToSeq, t.endSeq);
        }
        return new CompactionPlan(
                true,
                anchor != null ? anchor.summary() : "",
                List.copyOf(toCompact),
                compactUpToSeq,
                activeTurns.size(),
                safeKeep,
                estimatedTokens
        );
    }
}
