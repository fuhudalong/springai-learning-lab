package com.learning.ai.llm;

/**
 * 模型业务角色枚举（业务代码只认“角色”，不写死具体模型名或厂商）。
 *
 * - SMART  : 主 Agent 循环 / 多步工具调用 / 复杂规划
 * - FAST   : 便宜快速模型（后续用于记忆摘要浓缩、会话标题生成）
 * - VISION : 多模态视觉模型（后续用于地球截图自检）
 * - LOCAL  : 本地 Ollama 离线兜底（断网/涉密场景）
 */
public enum ModelRole {
    SMART,
    FAST,
    VISION,
    LOCAL;

    public static ModelRole fromString(String value) {
        if (value == null || value.isBlank()) {
            return SMART;
        }
        return ModelRole.valueOf(value.trim().toUpperCase());
    }
}
