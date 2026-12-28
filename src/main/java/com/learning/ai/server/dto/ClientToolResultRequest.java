package com.learning.ai.server.dto;

import jakarta.validation.constraints.NotBlank;

/**
 * 前端浏览器执行客户端工具（如读取真实相机、截图）后的回传请求体。
 */
public record ClientToolResultRequest(
        @NotBlank(message = "sessionId 不能为空")
        String sessionId,
        @NotBlank(message = "runId 不能为空")
        String runId,
        @NotBlank(message = "callId 不能为空")
        String callId,
        String result
) {
}
