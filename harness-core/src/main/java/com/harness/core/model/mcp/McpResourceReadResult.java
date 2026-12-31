package com.harness.core.model.mcp;

/**
 * 读取单个 MCP Resource 后的标准化文本/二进制摘要结果。
 */
public record McpResourceReadResult(
        String serverId,
        String uri,
        String mimeType,
        String textContent,
        boolean binary,
        int byteSize
) {
    public McpResourceReadResult {
        serverId = serverId != null ? serverId.trim() : "";
        uri = uri != null ? uri.trim() : "";
        mimeType = mimeType != null ? mimeType.trim() : "text/plain";
        textContent = textContent != null ? textContent : "";
    }
}
