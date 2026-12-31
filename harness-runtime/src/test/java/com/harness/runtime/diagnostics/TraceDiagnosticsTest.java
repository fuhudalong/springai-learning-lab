package com.harness.runtime.diagnostics;

import com.harness.core.model.HistoryEntry;
import com.harness.core.model.HistoryEventType;
import com.harness.core.model.RunStatus;
import com.harness.runtime.diagnostics.TraceDiagnosticsModels.DiagnosticItem;
import com.harness.runtime.diagnostics.TraceDiagnosticsModels.TraceDiagnosticsReport;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TraceDiagnosticsTest {

    @Test
    void detectsRagNoiseTruncationDoomLoopAndAggregatesStepMetrics() {
        List<HistoryEntry> entries = List.of(
                new HistoryEntry(1, "run-1", RunStatus.RUNNING, HistoryEventType.USER_MESSAGE, "查一个不存在的人", Map.of()),
                new HistoryEntry(2, "run-1", RunStatus.RUNNING, HistoryEventType.STEP_METRICS, "step-1",
                        Map.of("step", 1, "firstTokenMs", 4200L, "llmLatencyMs", 5100L, "totalTokens", 1200, "cachedTokens", 400)),
                new HistoryEntry(3, "run-1", RunStatus.RUNNING, HistoryEventType.TOOL_CALL, "searchKnowledge",
                        Map.of("step", 1, "tool", "searchKnowledge", "args", "{\"query\":\"foo\"}")),
                new HistoryEntry(4, "run-1", RunStatus.RUNNING, HistoryEventType.TOOL_RESULT,
                        "searchKnowledge: [1] 文档 | 相似度：0.270\n内容...[已截断，共省略 200 字符]",
                        Map.of("step", 1, "tool", "searchKnowledge", "durationMs", 240L)),
                new HistoryEntry(5, "run-1", RunStatus.RUNNING, HistoryEventType.TOOL_CALL, "searchKnowledge",
                        Map.of("step", 2, "tool", "searchKnowledge", "args", "{\"query\":\"foo\"}")),
                new HistoryEntry(6, "run-1", RunStatus.RUNNING, HistoryEventType.TOOL_CALL, "searchKnowledge",
                        Map.of("step", 3, "tool", "searchKnowledge", "args", "{\"query\":\"foo\"}")),
                new HistoryEntry(7, "run-1", RunStatus.RUNNING, HistoryEventType.STEP_METRICS, "step-3",
                        Map.of("step", 3, "firstTokenMs", 900L, "llmLatencyMs", 3000L, "totalTokens", 2000, "cachedTokens", 900)),
                new HistoryEntry(8, "run-1", RunStatus.COMPLETED, HistoryEventType.FINAL, "未找到相关记录。",
                        Map.of("stepsUsed", 3))
        );

        TraceDiagnosticsReport report = TraceDiagnosticsAnalyzer.analyzeLatestRun(entries);
        assertEquals("run-1", report.runId());
        assertEquals(3, report.stepCount());
        assertEquals(3, report.toolCallCount());
        assertEquals(8100L, report.totalLlmLatencyMs());
        assertEquals(240L, report.totalToolLatencyMs());
        assertEquals(3200, report.totalTokens());
        assertEquals(1300, report.cachedTokens());

        List<String> codes = report.findings().stream().map(DiagnosticItem::code).toList();
        assertTrue(codes.contains("DOOM_LOOP_DETECTED"));
        assertTrue(codes.contains("TOOL_OUTPUT_HARD_TRUNCATED"));
        assertTrue(codes.contains("LOW_RAG_SIMILARITY_NOISE"));
        assertTrue(codes.contains("HIGH_TTFT_SPIKE"));
        assertTrue(report.healthScore() < 60);

        String md = TraceReportExporter.exportMarkdown("s-test", "测试会话", entries);
        assertTrue(md.contains("# Agent Trace 诊断单"));
        assertTrue(md.contains("DOOM_LOOP_DETECTED"));

        String json = TraceReportExporter.exportJsonFixture("s-test", "测试会话", entries);
        assertTrue(json.contains("\"expectedTools\""));
        assertTrue(json.contains("searchKnowledge"));
    }
}
