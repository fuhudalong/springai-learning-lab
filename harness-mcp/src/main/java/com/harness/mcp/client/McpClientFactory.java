package com.harness.mcp.client;

import com.harness.mcp.model.McpServerConfig;

/**
 * MCP 客户端会话工厂 SPI（按配置创建 Streamable HTTP 或 SSE 会话）。
 */
public interface McpClientFactory {

    McpClientSession create(McpServerConfig config);
}
