package com.harness.core.model.mcp;

/**
 * 外部 MCP 服务器暴露的只读资源元信息（支持静态 Resource 与 URI Template）。
 */
public record McpResourceDescriptor(
        String serverId,
        String uri,
        String name,
        String title,
        String description,
        String mimeType,
        boolean template
) {
    public McpResourceDescriptor {
        serverId = serverId != null ? serverId.trim() : "";
        uri = uri != null ? uri.trim() : "";
        name = name != null ? name.trim() : uri;
        title = (title == null || title.isBlank()) ? name : title.trim();
        description = description != null ? description.trim() : "";
        mimeType = mimeType != null ? mimeType.trim() : "text/plain";
    }
}
