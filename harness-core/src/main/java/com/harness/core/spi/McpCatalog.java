package com.harness.core.spi;

import com.harness.core.model.mcp.McpResourceReadResult;
import com.harness.core.model.mcp.McpServerSummary;

import java.util.List;
import java.util.Optional;

/**
 * 外部 MCP 目录与只读资源查询 SPI（依赖倒置口）。
 *
 * <p>{@code harness-runtime} 的 {@code McpContextProvider} 只依赖本接口，完全不直接依赖 {@code harness-mcp}
 * 的协议栈或 SDK；具体实现由独立模块 {@code harness-mcp} 的 {@code McpHubService} 提供。</p>
 */
public interface McpCatalog {

    /** 返回当前处于 CONNECTED 状态的 MCP 服务器摘要（含 instructions 与可用资源清单） */
    List<McpServerSummary> listConnectedServers();

    /** 从指定 MCP 服务器读取单个资源（支持具体 URI 与模板实例化后的 URI） */
    Optional<McpResourceReadResult> readResource(String serverId, String uri);

    /** 根据 URI 自动匹配已连接服务器并读取资源 */
    Optional<McpResourceReadResult> readResourceByUri(String uri);
}
