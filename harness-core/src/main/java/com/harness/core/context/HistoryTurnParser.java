package com.harness.core.context;

import com.harness.core.model.HistoryEntry;
import com.harness.core.model.HistoryEventType;
import com.harness.core.model.RunStatus;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 历史事件流解析与 Token 估算协作者（包级私有，专为 {@link ContextProjector} 服务）。
 *
 * <p>单一职责：把线性的 {@link HistoryEntry} 清洗重组为完整的问答轮次（{@link ProjectedTurn}）、
 * 定位最新的 {@link HistoryEventType#COMPACTION} 检查点锚点，并提供统一口径的中英混排 Token 估算。</p>
 */
final class HistoryTurnParser {

    static final int RECENT_TOOL_DIGEST_TURNS = 3;
    static final int TURN_FRAMING_OVERHEAD_TOKENS = 16;
    static final String SUMMARY_ACK_TEXT =
            "已了解前期对话压缩摘要与关键进展，我将在此基础上继续协助处理后续任务。";

    private static final int MAX_DIGESTS_PER_TURN = 8;
    private static final int MAX_DIGEST_CHARS = 160;

    private HistoryTurnParser() {
    }

    /** 最近一次上下文压缩的锚点快照 */
    record CompactionAnchor(long eventSeq, long compactedUpToSeq, String summary) {
        String toUserMessageText() {
            return "[前期对话压缩摘要（已归档至事件 #" + compactedUpToSeq + "）]\n" + summary;
        }
    }

    /** 清洗后的单轮完整对话（记录起止事件序号、用户输入、近期工具要点与终态回复） */
    static final class ProjectedTurn {
        final long startSeq;
        long endSeq;
        final String userText;
        final List<String> toolDigests = new ArrayList<>();
        RunStatus finalStatus;
        String finalText;

        ProjectedTurn(long startSeq, String userText) {
            this.startSeq = startSeq;
            this.endSeq = startSeq;
            this.userText = userText;
        }

        boolean isUsable() {
            // FAILED 轮次（429/500/超时异常）直接丢弃，绝不污染模型上下文
            if (finalStatus == RunStatus.FAILED) {
                return false;
            }
            if (finalStatus == RunStatus.COMPLETED) {
                return finalText != null && !finalText.isBlank();
            }
            if (finalStatus == RunStatus.CANCELLED) {
                return true;
            }
            // 未写 FINAL 的崩溃悬挂轮：仅当有工具执行痕迹时按中断轮保留，否则丢弃以保证 user/assistant 严格交替
            return !toolDigests.isEmpty();
        }

        String renderAssistantText(boolean includeDigests) {
            StringBuilder sb = new StringBuilder();
            if (includeDigests && !toolDigests.isEmpty()) {
                sb.append("[本轮工具执行要点]\n");
                for (String d : toolDigests) {
                    sb.append("- ").append(d).append("\n");
                }
                sb.append("\n");
            }
            if (finalStatus == RunStatus.CANCELLED || finalStatus == null) {
                sb.append("[本轮任务已被中途停止；若外部状态已有部分变更，请以当前实时上下文为准]");
            } else {
                sb.append(finalText);
            }
            return sb.toString().trim();
        }
    }

    /** 查找历史中最新的一条有效 COMPACTION 压缩检查点 */
    static CompactionAnchor findLatestCompaction(List<HistoryEntry> historyEntries) {
        if (historyEntries == null || historyEntries.isEmpty()) {
            return null;
        }
        CompactionAnchor latest = null;
        for (HistoryEntry entry : historyEntries) {
            if (entry == null || entry.eventType() != HistoryEventType.COMPACTION) {
                continue;
            }
            String summary = entry.content() != null ? entry.content().trim() : "";
            if (summary.isEmpty()) {
                continue;
            }
            long upTo = extractLong(entry.payload(), "compactedUpToSeq", entry.seq());
            latest = new CompactionAnchor(entry.seq(), upTo, summary);
        }
        return latest;
    }

    /** 提取 seq 严格大于 afterSeq 的全部有效完整轮次 */
    static List<ProjectedTurn> extractCleanTurns(List<HistoryEntry> historyEntries, long afterSeq) {
        if (historyEntries == null || historyEntries.isEmpty()) {
            return List.of();
        }
        List<ProjectedTurn> turns = new ArrayList<>();
        ProjectedTurn current = null;

        for (HistoryEntry entry : historyEntries) {
            if (entry == null || entry.eventType() == null || entry.seq() <= afterSeq) {
                continue;
            }
            switch (entry.eventType()) {
                case USER_MESSAGE -> {
                    if (current != null && current.isUsable()) {
                        turns.add(current);
                    }
                    String text = entry.content() != null ? entry.content().trim() : "";
                    current = text.isEmpty() ? null : new ProjectedTurn(entry.seq(), text);
                }
                case TOOL_RESULT -> appendToolDigestIfEligible(current, entry);
                case FINAL -> {
                    if (current != null) {
                        current.endSeq = Math.max(current.endSeq, entry.seq());
                        current.finalStatus = entry.runStatus() != null ? entry.runStatus() : RunStatus.COMPLETED;
                        current.finalText = entry.content() != null ? entry.content().trim() : "";
                        if (current.isUsable()) {
                            turns.add(current);
                        }
                        current = null;
                    }
                }
                default -> {
                    // THINKING / TOOL_CALL / STEP_METRICS / COMPACTION 不直接投影为普通对话气泡
                }
            }
        }
        if (current != null && current.isUsable()) {
            turns.add(current);
        }
        return turns;
    }

    /** 按统一口径估算「压缩锚点 + 未压缩轮次」占用的总 Token 数 */
    static int estimateActiveHistoryTokens(CompactionAnchor anchor, List<ProjectedTurn> activeTurns) {
        int total = 0;
        if (anchor != null) {
            total += estimateTokens(anchor.toUserMessageText())
                    + estimateTokens(SUMMARY_ACK_TEXT)
                    + TURN_FRAMING_OVERHEAD_TOKENS;
        }
        int digestStartIdx = Math.max(0, activeTurns.size() - RECENT_TOOL_DIGEST_TURNS);
        for (int i = 0; i < activeTurns.size(); i++) {
            ProjectedTurn t = activeTurns.get(i);
            boolean includeDigests = (i >= digestStartIdx);
            total += estimateTokens(t.userText)
                    + estimateTokens(t.renderAssistantText(includeDigests))
                    + TURN_FRAMING_OVERHEAD_TOKENS;
        }
        return total;
    }

    /** 零依赖中英混排 Token 轻量估算器（中文 ~0.7/字、ASCII ~0.28/字符，乘 1.15 安全冗余） */
    static int estimateTokens(String text) {
        if (text == null || text.isEmpty()) {
            return 0;
        }
        double raw = 0.0;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            raw += (c <= 0x7F) ? 0.28 : 0.70;
        }
        return Math.max(1, (int) Math.ceil(raw * 1.15));
    }

    private static void appendToolDigestIfEligible(ProjectedTurn current, HistoryEntry entry) {
        if (current == null) {
            return;
        }
        current.endSeq = Math.max(current.endSeq, entry.seq());
        if (current.toolDigests.size() >= MAX_DIGESTS_PER_TURN) {
            return;
        }
        String toolName = entry.payload() != null && entry.payload().get("tool") != null
                ? String.valueOf(entry.payload().get("tool"))
                : "";
        // updatePlan 仅用于前端进度条展示，不占历史上下文预算
        if ("updatePlan".equals(toolName)) {
            return;
        }
        String digest = compactDigest(entry.content());
        if (!digest.isEmpty()) {
            current.toolDigests.add(digest);
        }
    }

    private static String compactDigest(String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        String flat = raw.replaceAll("\\s+", " ").trim();
        return flat.length() <= MAX_DIGEST_CHARS ? flat : flat.substring(0, MAX_DIGEST_CHARS) + "…";
    }

    private static long extractLong(Map<String, Object> payload, String key, long fallback) {
        if (payload == null) {
            return fallback;
        }
        Object raw = payload.get(key);
        if (raw instanceof Number n) {
            return n.longValue();
        }
        if (raw instanceof String s) {
            try {
                return Long.parseLong(s.trim());
            } catch (NumberFormatException ignored) {
                return fallback;
            }
        }
        return fallback;
    }
}
