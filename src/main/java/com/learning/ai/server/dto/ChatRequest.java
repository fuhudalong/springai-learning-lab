package com.learning.ai.server.dto;

import jakarta.validation.constraints.NotBlank;

/**
 * 统一对话请求 DTO。
 * 使用 Java record 减少样板代码。
 *
 * @param sessionId 会话 ID，用于多轮对话记忆隔离（为空时 Controller 可给默认值）
 * @param message   用户输入的问题
 */
public record ChatRequest(
        String sessionId,
        @NotBlank(message = "message 不能为空") String message
) {
    public String effectiveSessionId() {
        return (sessionId == null || sessionId.isBlank()) ? "default-session" : sessionId;
    }
}
