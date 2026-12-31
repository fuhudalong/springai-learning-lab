package com.harness.core.model;

/**
 * agent_history 纯通用运行事件类型枚举（替代裸字符串，避免拼写错误）。
 */
public enum HistoryEventType {
    USER_MESSAGE,
    THINKING,
    TOOL_CALL,
    TOOL_RESULT,
    FINAL,
    /** 单步 LLM 推理用量与耗时快照（payload 存 step / firstTokenMs / llmLatencyMs / promptTokens / completionTokens / cachedTokens） */
    STEP_METRICS,
    /** 上下文自动/手动压缩检查点（content 存结构化摘要，payload 存 compactedUpToSeq 与 Token 节省统计） */
    COMPACTION;

    public static HistoryEventType fromDbValue(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return HistoryEventType.valueOf(raw.trim().toUpperCase());
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }
}
