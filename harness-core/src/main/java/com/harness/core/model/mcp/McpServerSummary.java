package com.harness.core.model.mcp;

import java.util.List;

/**
 * 已连接 MCP 服务器的只读能力快照（供 runtime/context 的 McpContextProvider 拼装轻量上下文，零业务耦合）。
 */
public record McpServerSummary(
        String id,
        String displayName,
        String status,
        String instructions,
        String previewUrl,
        int toolCount,
        List<McpResourceDescriptor> resources
) {
    public McpServerSummary {
        id = id != null ? id.trim() : "";
        displayName = (displayName == null || displayName.isBlank()) ? id : displayName.trim();
        status = status != null ? status.trim() : "DISCONNECTED";
        instructions = instructions != null ? instructions.trim() : "";
        previewUrl = previewUrl != null ? previewUrl.trim() : "";
        resources = resources != null ? List.copyOf(resources) : List.of();
    }
}
