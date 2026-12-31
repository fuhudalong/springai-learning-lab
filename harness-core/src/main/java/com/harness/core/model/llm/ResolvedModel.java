package com.harness.core.model.llm;

import org.springframework.ai.chat.model.ChatModel;

/**
 * 解析后的可用模型句柄（由 llm.ModelRouter 返回给 core.agent.AgentLoop）。
 *
 * @param endpointId     数据库端点唯一 ID
 * @param modelName      上游模型标识名
 * @param chatModel      可直接调用的 Spring AI ChatModel
 * @param supportsVision 当前模型是否原生支持多模态图像输入（决定工具返回图片是直塞主模型还是走 VISION 桥接）
 */
public record ResolvedModel(
        String endpointId,
        String modelName,
        ChatModel chatModel,
        boolean supportsVision
) {
    /** 向后兼容的 3 参构造器（默认按纯文本模型处理） */
    public ResolvedModel(String endpointId, String modelName, ChatModel chatModel) {
        this(endpointId, modelName, chatModel, false);
    }
}
