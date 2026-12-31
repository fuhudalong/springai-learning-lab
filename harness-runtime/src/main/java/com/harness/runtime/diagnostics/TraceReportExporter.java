package com.harness.runtime.diagnostics;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.harness.core.model.HistoryEntry;
import com.harness.core.model.HistoryEventType;
import com.harness.runtime.diagnostics.TraceDiagnosticsModels.DiagnosticItem;
import com.harness.runtime.diagnostics.TraceDiagnosticsModels.TraceDiagnosticsReport;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 运行轨迹诊断单导出器（归位至 {@code runtime/diagnostics}，职责单一：将分析结果渲染为 Markdown 诊断单或 JSON 回归夹具）。
 */
public final class TraceReportExporter {

    private static final ObjectMapper PRETTY_JSON = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);

    private TraceReportExporter() {
    }

    /** 导出指定会话最新一轮运行的 Markdown 诊断单（适合复盘笔记或 Issue） */
    public static String exportMarkdown(String sessionId, String sessionTitle, List<HistoryEntry> allEntries) {
        List<HistoryEntry> run = TraceDiagnosticsAnalyzer.extractLatestRun(allEntries);
        TraceDiagnosticsReport report = TraceDiagnosticsAnalyzer.analyzeLatestRun(allEntries);
        String userPrompt = firstContentOf(run, HistoryEventType.USER_MESSAGE);
        String finalReply = lastContentOf(run, HistoryEventType.FINAL);

        StringBuilder sb = new StringBuilder();
        sb.append("# Agent Trace 诊断单：").append(sessionTitle != null ? sessionTitle : sessionId).append("\n\n");
        sb.append("- **Session ID**: `").append(sessionId).append("` | **Run ID**: `").append(report.runId()).append("`\n");
        sb.append("- **健康分**: ").append(report.healthScore()).append("/100 | **步数**: ").append(report.stepCount())
                .append(" | **工具调用**: ").append(report.toolCallCount()).append(" 次\n");
        sb.append("- **模型耗时**: ").append(report.totalLlmLatencyMs()).append(" ms | **工具耗时**: ")
                .append(report.totalToolLatencyMs()).append(" ms | **总 Tokens**: ").append(report.totalTokens())
                .append(" (Cached: ").append(report.cachedTokens()).append(")\n\n");

        sb.append("## 1. 用户输入\n```text\n").append(userPrompt).append("\n```\n\n");
        sb.append("## 2. 自动诊断发现（").append(report.findings().size()).append("）\n");
        if (report.findings().isEmpty()) {
            sb.append("- 未检出异常告警，轨迹健康。\n\n");
        } else {
            for (DiagnosticItem d : report.findings()) {
                sb.append("- **[").append(d.severity().toUpperCase()).append("] ").append(d.title())
                        .append("** (`").append(d.code()).append("`)\n")
                        .append("  - 现象：").append(d.detail()).append("\n")
                        .append("  - 建议：").append(d.suggestion()).append("\n");
            }
            sb.append("\n");
        }

        sb.append("## 3. 事件轨迹时间线\n| Seq | 类型 | Step | 工具/摘要 | 耗时 |\n| :---: | :--- | :---: | :--- | :---: |\n");
        for (HistoryEntry e : run) {
            Map<String, Object> p = e.payload() != null ? e.payload() : Map.of();
            String stepStr = p.get("step") != null ? "S" + p.get("step") : "-";
            String label = buildTimelineLabel(e, p);
            long dur = e.eventType() == HistoryEventType.STEP_METRICS
                    ? TraceDiagnosticsAnalyzer.toLong(p.get("llmLatencyMs"), 0L)
                    : TraceDiagnosticsAnalyzer.toLong(p.get("durationMs"), 0L);
            sb.append("| #").append(e.seq()).append(" | `").append(e.eventType().name()).append("` | ")
                    .append(stepStr).append(" | ").append(label.replace("|", "\\|")).append(" | ")
                    .append(dur > 0 ? dur + "ms" : "-").append(" |\n");
        }
        sb.append("\n## 4. 最终回复节选\n```text\n").append(clipOneLine(finalReply, 1200)).append("\n```\n");
        return sb.toString();
    }

    /** 导出指定会话最新一轮运行的 JSON 回归用例夹具 */
    public static String exportJsonFixture(String sessionId, String sessionTitle, List<HistoryEntry> allEntries) {
        List<HistoryEntry> run = TraceDiagnosticsAnalyzer.extractLatestRun(allEntries);
        TraceDiagnosticsReport report = TraceDiagnosticsAnalyzer.analyzeLatestRun(allEntries);
        String userPrompt = firstContentOf(run, HistoryEventType.USER_MESSAGE);
        List<String> toolsUsed = run.stream()
                .filter(e -> e.eventType() == HistoryEventType.TOOL_CALL)
                .map(e -> e.payload() != null && e.payload().get("tool") != null
                        ? String.valueOf(e.payload().get("tool"))
                        : (e.content() != null ? e.content() : ""))
                .distinct()
                .toList();

        Map<String, Object> fixture = new LinkedHashMap<>();
        fixture.put("sessionId", sessionId);
        fixture.put("sessionTitle", sessionTitle);
        fixture.put("runId", report.runId());
        fixture.put("query", userPrompt);
        fixture.put("expectedTools", toolsUsed);
        fixture.put("maxSteps", Math.max(2, report.stepCount()));
        fixture.put("baselineMetrics", Map.of(
                "healthScore", report.healthScore(),
                "totalLlmLatencyMs", report.totalLlmLatencyMs(),
                "totalToolLatencyMs", report.totalToolLatencyMs(),
                "totalTokens", report.totalTokens(),
                "cachedTokens", report.cachedTokens()
        ));
        fixture.put("diagnostics", report.findings());
        try {
            return PRETTY_JSON.writeValueAsString(fixture);
        } catch (Exception ex) {
            return "{\"error\":\"" + ex.getMessage() + "\"}";
        }
    }

    private static String buildTimelineLabel(HistoryEntry e, Map<String, Object> p) {
        if (e.eventType() == HistoryEventType.TOOL_CALL || e.eventType() == HistoryEventType.TOOL_RESULT) {
            return TraceDiagnosticsAnalyzer.str(p.get("tool"), e.content());
        }
        if (e.eventType() == HistoryEventType.STEP_METRICS) {
            return "tokens=" + TraceDiagnosticsAnalyzer.toInt(p.get("totalTokens"), 0)
                    + ", ttft=" + TraceDiagnosticsAnalyzer.toLong(p.get("firstTokenMs"), 0L) + "ms";
        }
        return clipOneLine(e.content(), 60);
    }

    private static String firstContentOf(List<HistoryEntry> run, HistoryEventType type) {
        return run.stream()
                .filter(e -> e.eventType() == type)
                .map(e -> e.content() != null ? e.content() : "")
                .findFirst().orElse("");
    }

    private static String lastContentOf(List<HistoryEntry> run, HistoryEventType type) {
        return run.stream()
                .filter(e -> e.eventType() == type)
                .map(e -> e.content() != null ? e.content() : "")
                .reduce((a, b) -> b).orElse("");
    }

    private static String clipOneLine(String text, int maxChars) {
        if (text == null || text.isBlank()) return "";
        String flat = text.replaceAll("\\s+", " ").trim();
        return flat.length() <= maxChars ? flat : flat.substring(0, maxChars) + "...";
    }
}
