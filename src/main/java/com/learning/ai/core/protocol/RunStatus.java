package com.learning.ai.core.protocol;

/**
 * 单次 Agent 运行（run）的生命周期状态（替代裸字符串 "running"/"completed"）。
 */
public enum RunStatus {
    RUNNING("running"),
    COMPLETED("completed"),
    CANCELLED("cancelled"),
    FAILED("failed");

    private final String dbValue;

    RunStatus(String dbValue) {
        this.dbValue = dbValue;
    }

    public String dbValue() {
        return dbValue;
    }

    public static RunStatus fromDbValue(String raw) {
        if (raw == null || raw.isBlank()) {
            return COMPLETED;
        }
        for (RunStatus s : values()) {
            if (s.dbValue.equalsIgnoreCase(raw.trim())) {
                return s;
            }
        }
        return COMPLETED;
    }
}
