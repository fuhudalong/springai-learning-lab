package com.learning.ai.core.protocol;

import org.springframework.ai.chat.model.ChatModel;

/**
 * 解析后的可用模型句柄（由 llm.ModelRouter 返回给 core.agent.AgentLoop）。
 */
public record ResolvedModel(
        String endpointId,
        String modelName,
        ChatModel chatModel
) {
}
