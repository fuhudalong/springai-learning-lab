package com.harness.mcp.model;

import com.harness.core.model.mcp.McpResourceDescriptor;

import java.time.OffsetDateTime;
import java.util.List;

/**
 * 面向前端管理台与观测接口的 MCP 服务器脱敏视图（严禁回传敏感 Header 值，仅暴露 headerKeys）。
 */
public record McpServerView(
        String id,
        String displayName,
        String transport,
        String endpointUrl,
        String previewUrl,
        List<String> headerKeys,
        int timeoutSeconds,
        boolean enabled,
        String status,
        String lastError,
        String serverName,
        String serverVersion,
        String instructions,
        int toolCount,
        List<McpToolInfo> tools,
        List<McpResourceDescriptor> resources,
        OffsetDateTime lastConnectedAt
) {
    /** 面向前端展示的单个 MCP 工具元信息 */
    public record McpToolInfo(
            String localName,
            String llmName,
            String displayName,
            String description
    ) {
    }
}
