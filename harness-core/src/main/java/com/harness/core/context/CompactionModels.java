package com.harness.core.context;

import java.util.List;

/**
 * 上下文自动/手动压缩的纯核心值对象集合（零框架依赖）。
 */
public final class CompactionModels {

    private CompactionModels() {
    }

    /** 待压缩的单轮对话精简快照 */
    public record TurnExcerpt(
            long startSeq,
            long endSeq,
            String userText,
            String assistantText
    ) {
    }

    /** 压缩前置分析计划（由 ContextProjector 纯确定性计算） */
    public record CompactionPlan(
            boolean needed,
            String priorSummary,
            List<TurnExcerpt> turnsToCompact,
            long compactUpToSeq,
            int uncompactedTurns,
            int keptRecentTurns,
            int estimatedTokensBefore
    ) {
        public static CompactionPlan notNeeded(int uncompactedTurns, int estimatedTokens) {
            return new CompactionPlan(false, "", List.of(), 0L, uncompactedTurns, uncompactedTurns, estimatedTokens);
        }
    }

    /** 面向前端水位条与调试接口的会话上下文占用快照 */
    public record ContextUsageSnapshot(
            int totalCleanTurns,
            int uncompactedTurns,
            int estimatedTokens,
            int maxHistoryTokens,
            int compactionTriggerTokens,
            boolean hasCompaction,
            Long latestCompactionSeq,
            String latestSummary
    ) {
    }

    /** 单次上下文压缩的执行结果（支持自动触发与手动触发） */
    public record CompactionOutcome(
            boolean compacted,
            Long seq,
            long compactedUpToSeq,
            int compactedTurns,
            int keptRecentTurns,
            int beforeTokens,
            int afterTokens,
            int savedTokens,
            String modelName,
            String trigger,
            String summary,
            String message
    ) {
        public static CompactionOutcome skipped(String trigger, String reason, int beforeTokens) {
            return new CompactionOutcome(
                    false, null, 0L, 0, 0, beforeTokens, beforeTokens, 0, "", trigger, "", reason
            );
        }
    }
}
