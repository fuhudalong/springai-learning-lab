package com.harness.mcp.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * MCPHub 客户端全局配置（前缀 {@code harness.mcp}）。
 */
@Component
@ConfigurationProperties(prefix = "harness.mcp")
public class McpProperties {

    /** 持久化 MCP 服务器清单的本地 JSON 文件路径（默认工作目录下 .harness/mcp-servers.json） */
    private String configPath = ".harness/mcp-servers.json";

    /** 首次初始化配置文件时是否预置本地 aiforgis 三维 GIS MCP Server 条目（未启动时自动静默降级为 DISCONNECTED） */
    private boolean seedDefaultAiforgis = true;

    /** 应用就绪后是否在后台虚拟线程自动尝试连接所有已启用的 MCP Server */
    private boolean autoConnectOnStartup = true;

    /** 单个 MCP 工具/资源调用默认超时（秒） */
    private int defaultTimeoutSeconds = 25;

    public String getConfigPath() {
        return configPath;
    }

    public void setConfigPath(String configPath) {
        this.configPath = configPath;
    }

    public boolean isSeedDefaultAiforgis() {
        return seedDefaultAiforgis;
    }

    public void setSeedDefaultAiforgis(boolean seedDefaultAiforgis) {
        this.seedDefaultAiforgis = seedDefaultAiforgis;
    }

    public boolean isAutoConnectOnStartup() {
        return autoConnectOnStartup;
    }

    public void setAutoConnectOnStartup(boolean autoConnectOnStartup) {
        this.autoConnectOnStartup = autoConnectOnStartup;
    }

    public int getDefaultTimeoutSeconds() {
        return defaultTimeoutSeconds;
    }

    public void setDefaultTimeoutSeconds(int defaultTimeoutSeconds) {
        this.defaultTimeoutSeconds = defaultTimeoutSeconds;
    }
}
