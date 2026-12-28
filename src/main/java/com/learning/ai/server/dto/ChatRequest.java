package com.learning.ai.server.dto;

import jakarta.validation.constraints.NotBlank;

import java.util.List;

/**
 * 统一对话请求 DTO。
 *
 * @param sessionId       会话 ID，用于多轮对话记忆隔离
 * @param message         用户输入的问题
 * @param modelEndpointId 可选：前端指定的模型端点 ID（为空时按默认 SMART 路由）
 * @param thinkingLevel   可选：思考深度档位（low / medium / high，仅对 supportsThinking=true 的模型生效）
 * @param kbIds           可选：前端通过 @ 显式选中的知识库 ID 列表
 */
public record ChatRequest(
        String sessionId,
        @NotBlank(message = "message 不能为空") String message,
        String modelEndpointId,
        String thinkingLevel,
        List<String> kbIds
) {
    public String effectiveSessionId() {
        return (sessionId == null || sessionId.isBlank()) ? "default-session" : sessionId;
    }
}
