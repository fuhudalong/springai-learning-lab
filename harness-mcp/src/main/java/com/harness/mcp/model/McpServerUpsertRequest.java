package com.harness.mcp.model;

import java.util.Map;

/**
 * 新增或更新 MCP 服务器配置请求 DTO。
 */
public record McpServerUpsertRequest(
        String id,
        String displayName,
        String transport,
        String endpointUrl,
        String previewUrl,
        Map<String, String> headers,
        Boolean clearHeaders,
        Integer timeoutSeconds,
        Boolean enabled
) {
}
