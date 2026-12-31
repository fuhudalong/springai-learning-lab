package com.harness.runtime.diagnostics;

import java.util.List;

/**
 * 运行轨迹健康诊断的值对象集合（从原 core/agent/TraceAnalyzer 迁出至 runtime/diagnostics，保持纯核心层精简）。
 */
public final class TraceDiagnosticsModels {

    private TraceDiagnosticsModels() {
    }

    public record DiagnosticItem(
            String code,
            String severity,
            String title,
            String detail,
            String suggestion,
            Integer step
    ) {
    }

    public record TraceDiagnosticsReport(
            String runId,
            int healthScore,
            int stepCount,
            int toolCallCount,
            long totalLlmLatencyMs,
            long totalToolLatencyMs,
            int totalTokens,
            int cachedTokens,
            List<DiagnosticItem> findings
    ) {
        public static TraceDiagnosticsReport empty() {
            return new TraceDiagnosticsReport("", 100, 0, 0, 0L, 0L, 0, 0, List.of());
        }
    }
}
