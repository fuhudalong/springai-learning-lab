package com.learning.ai.core.protocol;

/**
 * 模型业务角色枚举（放在 core/protocol，保证 core 不反向依赖 host/llm）。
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
