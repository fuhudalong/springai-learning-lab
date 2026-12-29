package com.learning.ai.core.protocol;

/**
 * agent_history 事件类型枚举（替代裸字符串，避免拼写错误）。
 */
public enum HistoryEventType {
    USER_MESSAGE,
    THINKING,
    TOOL_CALL,
    TOOL_RESULT,
    SCENE_PATCH,
    FINAL;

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
