package com.learning.ai.core.agent;

import com.learning.ai.core.protocol.ModelRole;

/**
 * 智能体角色配置（主智能体与子智能体各自持有自己的 Prompt 与预算，平级复用同一个 {@link AgentLoop}）。
 */
public record AgentProfile(
        String name,
        ModelRole modelRole,
        String systemPrompt,
        int maxSteps
) {
}
