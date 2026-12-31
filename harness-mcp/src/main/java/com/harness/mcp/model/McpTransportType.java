package com.harness.mcp.model;

/**
 * MCP 远程传输协议类型。
 */
public enum McpTransportType {
    /** MCP 2025-03 标准 Streamable HTTP（如 aiforgis /mcp） */
    STREAMABLE_HTTP,
    /** 经典 HTTP+SSE 传输协议（如 /sse） */
    SSE;

    public static McpTransportType fromString(String raw) {
        if (raw == null || raw.isBlank()) {
            return STREAMABLE_HTTP;
        }
        String norm = raw.trim().toUpperCase().replace('-', '_');
        if ("STREAMABLE".equals(norm) || "HTTP".equals(norm) || "STREAMABLE_HTTP".equals(norm)) {
            return STREAMABLE_HTTP;
        }
        if ("SSE".equals(norm)) {
            return SSE;
        }
        throw new IllegalArgumentException("不支持的 MCP 传输协议：" + raw + "（可选：STREAMABLE_HTTP | SSE）");
    }
}
