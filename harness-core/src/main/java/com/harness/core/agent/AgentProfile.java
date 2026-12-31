package com.harness.core.agent;

import com.harness.core.model.llm.ModelRole;

/**
 * 智能体角色配置（主智能体与子智能体各自持有自己的 Prompt 与预算，平级复用同一个 {@link AgentLoop}）。
 */
public record AgentProfile(
        String name,
        ModelRole modelRole,
        String systemPrompt,
        int maxSteps,
        String modelEndpointId,
        String thinkingLevel
) {
    public AgentProfile(String name, ModelRole modelRole, String systemPrompt, int maxSteps) {
        this(name, modelRole, systemPrompt, maxSteps, null, null);
    }
}
