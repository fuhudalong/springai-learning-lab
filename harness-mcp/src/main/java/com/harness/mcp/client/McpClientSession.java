package com.harness.mcp.client;

import io.modelcontextprotocol.spec.McpSchema;

import java.util.List;
import java.util.Map;

/**
 * MCP 客户端会话抽象接口（薄包装 {@code McpSyncClient}，便于离线单测注入 Fake 会话而不依赖真实网络）。
 */
public interface McpClientSession extends AutoCloseable {

    McpSchema.InitializeResult initialize();

    List<McpSchema.Tool> listTools();

    McpSchema.CallToolResult callTool(String toolName, Map<String, Object> arguments);

    List<McpSchema.Resource> listResources();

    List<McpSchema.ResourceTemplate> listResourceTemplates();

    McpSchema.ReadResourceResult readResource(String uri);

    @Override
    void close();
}
