package com.harness.runtime.diagnostics;

import com.harness.core.model.HistoryEntry;
import com.harness.core.model.HistoryEventType;
import com.harness.core.model.RunStatus;
import com.harness.runtime.diagnostics.TraceDiagnosticsModels.DiagnosticItem;
import com.harness.runtime.diagnostics.TraceDiagnosticsModels.TraceDiagnosticsReport;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 运行轨迹健康体检分析器（归位至 {@code runtime/diagnostics}，职责单一：只做规则分析与打分，报告导出归 {@link TraceReportExporter}）。
 *
 * <p>基于 {@code agent_history} 最新一轮运行事件，识别 6 类典型异常：
 * 重复工具死循环、工具输出硬截断、低相似度 RAG 噪音、工具报错/自愈/审批拦截、高首字延迟及旧记录步级用量缺失。</p>
 */
public final class TraceDiagnosticsAnalyzer {

    private static final Pattern RAG_SCORE_PATTERN = Pattern.compile("相似度[：:]\\s*([0-9]+\\.[0-9]+)");
    private static final long HIGH_TTFT_THRESHOLD_MS = 3_500L;
    private static final double LOW_RAG_SIMILARITY_THRESHOLD = 0.40;

    private TraceDiagnosticsAnalyzer() {
    }

    /** 对会话历史中最新一轮运行执行健康体检 */
    public static TraceDiagnosticsReport analyzeLatestRun(List<HistoryEntry> allEntries) {
        List<HistoryEntry> runEntries = extractLatestRun(allEntries);
        if (runEntries.isEmpty()) {
            return TraceDiagnosticsReport.empty();
        }
        String runId = runEntries.get(0).runId() != null ? runEntries.get(0).runId() : "";
        RunStats stats = collectRunStats(runEntries);
        List<DiagnosticItem> findings = evaluateFindings(stats);
        int score = computeHealthScore(findings);

        return new TraceDiagnosticsReport(
                runId,
                score,
                Math.max(1, stats.maxStep),
                stats.toolCallCount,
                stats.totalLlmMs,
                stats.totalToolMs,
                stats.totalTokens,
                stats.cachedTokens,
                List.copyOf(findings)
        );
    }

    /** 提取历史中最近一轮有效运行（忽略 COMPACTION 检查点事件） */
    static List<HistoryEntry> extractLatestRun(List<HistoryEntry> allEntries) {
        if (allEntries == null || allEntries.isEmpty()) {
            return List.of();
        }
        String latestRunId = null;
        for (int i = allEntries.size() - 1; i >= 0; i--) {
            HistoryEntry e = allEntries.get(i);
            if (e != null && e.eventType() != HistoryEventType.COMPACTION
                    && e.runId() != null && !e.runId().isBlank()) {
                latestRunId = e.runId();
                break;
            }
        }
        if (latestRunId == null) {
            return List.of();
        }
        String target = latestRunId;
        List<HistoryEntry> out = new ArrayList<>();
        for (HistoryEntry e : allEntries) {
            if (e != null && target.equals(e.runId())) {
                out.add(e);
            }
        }
        return out;
    }

    private static RunStats collectRunStats(List<HistoryEntry> runEntries) {
        RunStats s = new RunStats();
        for (HistoryEntry e : runEntries) {
            Map<String, Object> p = e.payload() != null ? e.payload() : Map.of();
            s.maxStep = Math.max(s.maxStep, toInt(p.get("step"), 0));

            switch (e.eventType()) {
                case STEP_METRICS -> {
                    s.stepMetricsEvents++;
                    s.peakTtftMs = Math.max(s.peakTtftMs, toLong(p.get("firstTokenMs"), 0L));
                    s.totalLlmMs += Math.max(0L, toLong(p.get("llmLatencyMs"), 0L));
                    s.totalTokens += Math.max(0, toInt(p.get("totalTokens"), 0));
                    s.cachedTokens += Math.max(0, toInt(p.get("cachedTokens"), 0));
                }
                case TOOL_CALL -> {
                    s.toolCallCount++;
                    String tool = str(p.get("tool"), e.content());
                    String args = str(p.get("args"), "");
                    String sig = tool + "::" + (args.length() > 120 ? args.substring(0, 120) : args);
                    s.toolCallSigCount.merge(sig, 1, Integer::sum);
                }
                case TOOL_RESULT -> {
                    s.totalToolMs += Math.max(0L, toLong(p.get("durationMs"), 0L));
                    String content = e.content() != null ? e.content() : "";
                    String tool = str(p.get("tool"), "");
                    if (content.contains("...[已截断") || content.contains("已自动折叠")) {
                        s.truncatedTools++;
                    }
                    if (content.contains("[工具错误]") || content.contains("[参数自愈]")
                            || content.contains("[未知工具自愈]") || content.contains("[执行异常自愈]")
                            || content.contains("[审批拦截]")) {
                        s.healingOrErrorTools++;
                    }
                    if ("searchKnowledge".equals(tool) && isLowSimilarityRagNoise(content)) {
                        s.lowRagNoiseCalls++;
                    }
                }
                case FINAL -> {
                    s.terminalStatus = e.runStatus();
                    s.maxStep = Math.max(s.maxStep, toInt(p.get("stepsUsed"), 0));
                    if (s.stepMetricsEvents == 0) {
                        // 兼容步级记账上线前落库的旧会话记录
                        s.peakTtftMs = Math.max(s.peakTtftMs, toLong(p.get("firstTokenMs"), 0L));
                        s.totalLlmMs = Math.max(s.totalLlmMs, toLong(p.get("llmLatencyMs"), 0L));
                        s.totalTokens = Math.max(s.totalTokens, toInt(p.get("totalTokens"), 0));
                        s.cachedTokens = Math.max(s.cachedTokens, toInt(p.get("cachedTokens"), 0));
                    }
                }
                default -> {
                    // USER_MESSAGE / THINKING / COMPACTION
                }
            }
        }
        return s;
    }

    private static List<DiagnosticItem> evaluateFindings(RunStats s) {
        List<DiagnosticItem> findings = new ArrayList<>();

        for (Map.Entry<String, Integer> entry : s.toolCallSigCount.entrySet()) {
            if (entry.getValue() >= 3) {
                findings.add(new DiagnosticItem(
                        "DOOM_LOOP_DETECTED", "critical",
                        "疑似重复工具死循环（" + entry.getValue() + " 次）",
                        "同一工具使用相同参数被连续调用：" + entry.getKey(),
                        "检查工具错误提示是否清晰，或在 AgentLoop 中为连续重复签名加熔断纠偏。",
                        null
                ));
            }
        }
        if (s.truncatedTools > 0) {
            findings.add(new DiagnosticItem(
                    "TOOL_OUTPUT_HARD_TRUNCATED", "warning",
                    "存在 " + s.truncatedTools + " 次工具输出硬截断",
                    "超 4000 字的工具返回被截掉尾部，可能导致模型丢细节或反复重试。",
                    "后续可将大输出落盘至 /workspace/.harness-tmp/ 并返回文件路径 + 摘要供 Read 按需查阅。",
                    null
            ));
        }
        if (s.lowRagNoiseCalls > 0) {
            findings.add(new DiagnosticItem(
                    "LOW_RAG_SIMILARITY_NOISE", "warning",
                    "知识库检索命中低分噪音（" + s.lowRagNoiseCalls + " 次）",
                    "searchKnowledge 返回的全部切片最高余弦相似度低于 " + LOW_RAG_SIMILARITY_THRESHOLD + "，容易诱发无效多轮重搜。",
                    "建议为 KnowledgeBaseService.search() 增设 minScore 截断阈值，并结合 BM25 混合检索。",
                    null
            ));
        }
        if (s.healingOrErrorTools > 0) {
            findings.add(new DiagnosticItem(
                    "TOOL_ERROR_OR_HEALING", "info",
                    "工具执行触发 " + s.healingOrErrorTools + " 次自愈/拦截/报错",
                    "本轮存在参数自愈、安全守卫拦截或工具执行失败，请展开下方工具卡片确认是否符合预期。",
                    "高频参数错误可收紧工具 JSON Schema 描述；预期内的安全拦截属于正常护栏。",
                    null
            ));
        }
        if (s.peakTtftMs > HIGH_TTFT_THRESHOLD_MS) {
            findings.add(new DiagnosticItem(
                    "HIGH_TTFT_SPIKE", "warning",
                    "首字延迟偏高（峰值 " + s.peakTtftMs + " ms）",
                    "单步等待超过 " + HIGH_TTFT_THRESHOLD_MS + " ms 才收到首字。",
                    "检查上下文长度与 Prompt Cache 命中率，或简单任务切换到 FAST 端点。",
                    null
            ));
        }
        if (s.maxStep >= 2 && s.stepMetricsEvents == 0) {
            findings.add(new DiagnosticItem(
                    "LEGACY_MISSING_STEP_METRICS", "info",
                    "历史旧记录缺少步级 Token 明细",
                    "该轮运行产生于步级记账上线之前，仅保存了最后一步用量；新发起的多步对话已自动按步完整记账。",
                    "重新发送一轮多步任务即可看到完整的每步耗时与累计 Token 瀑布流。",
                    null
            ));
        }
        if (s.terminalStatus == RunStatus.FAILED) {
            findings.add(new DiagnosticItem(
                    "RUN_FAILED", "critical",
                    "本轮运行异常终止（FAILED）",
                    "运行因上游接口错误或运行时异常中止。",
                    "可点击「导出诊断单」保留现场并固化为离线回归测试。",
                    null
            ));
        }
        return findings;
    }

    private static int computeHealthScore(List<DiagnosticItem> findings) {
        int score = 100;
        for (DiagnosticItem item : findings) {
            if ("critical".equals(item.severity())) {
                score -= 25;
            } else if ("warning".equals(item.severity())) {
                score -= 10;
            } else {
                score -= 3;
            }
        }
        return Math.max(0, Math.min(100, score));
    }

    private static boolean isLowSimilarityRagNoise(String content) {
        Matcher m = RAG_SCORE_PATTERN.matcher(content);
        double maxScore = -1.0;
        while (m.find()) {
            try {
                maxScore = Math.max(maxScore, Double.parseDouble(m.group(1)));
            } catch (NumberFormatException ignored) {
                // ignore malformed score
            }
        }
        return maxScore >= 0.0 && maxScore < LOW_RAG_SIMILARITY_THRESHOLD;
    }

    static int toInt(Object v, int fallback) {
        if (v instanceof Number n) return n.intValue();
        if (v instanceof String s) {
            try { return Integer.parseInt(s.trim()); } catch (NumberFormatException ignored) { return fallback; }
        }
        return fallback;
    }

    static long toLong(Object v, long fallback) {
        if (v instanceof Number n) return n.longValue();
        if (v instanceof String s) {
            try { return Long.parseLong(s.trim()); } catch (NumberFormatException ignored) { return fallback; }
        }
        return fallback;
    }

    static String str(Object v, String fallback) {
        if (v != null && !String.valueOf(v).isBlank()) {
            return String.valueOf(v);
        }
        return fallback != null ? fallback : "";
    }

    private static final class RunStats {
        int maxStep;
        int stepMetricsEvents;
        int toolCallCount;
        long totalLlmMs;
        long totalToolMs;
        int totalTokens;
        int cachedTokens;
        long peakTtftMs;
        int truncatedTools;
        int healingOrErrorTools;
        int lowRagNoiseCalls;
        RunStatus terminalStatus;
        final Map<String, Integer> toolCallSigCount = new LinkedHashMap<>();
    }
}
