package com.learning.ai.core.model;

/**
 * 纯通用 Agent 运行结果（零领域耦合，替代旧的 GeoAgentResponse）。
 *
 * @param reply     本轮最终回复文本
 * @param stepsUsed 实际消耗的推理步数
 * @param modelName 本轮实际执行的模型名称
 */
public record AgentRunResult(
        String reply,
        int stepsUsed,
        String modelName
) {
}
