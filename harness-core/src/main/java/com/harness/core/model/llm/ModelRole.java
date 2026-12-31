package com.harness.core.model.llm;

/**
 * 模型业务角色枚举（放在 core.model.llm，保证 core 不反向依赖 harness-llm）。
 */
public enum ModelRole {
    SMART,
    FAST,
    VISION,
    LOCAL,
    EMBEDDING;

    public static ModelRole fromString(String value) {
        if (value == null || value.isBlank()) {
            return SMART;
        }
        return ModelRole.valueOf(value.trim().toUpperCase());
    }
}
