package com.harness.mcp.client;

import com.harness.mcp.model.McpServerConfig;
import com.harness.mcp.model.McpTransportType;
import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.client.transport.HttpClientSseClientTransport;
import io.modelcontextprotocol.client.transport.HttpClientStreamableHttpTransport;
import io.modelcontextprotocol.spec.McpClientTransport;
import io.modelcontextprotocol.spec.McpSchema;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Map;

/**
 * 基于官方 Java MCP SDK（{@code io.modelcontextprotocol.sdk:mcp-core}）的客户端会话工厂。
 *
 * <p>原生使用 JDK 21 {@code java.net.http.HttpClient} 传输层，支持：</p>
 * <ul>
 *   <li>{@link McpTransportType#STREAMABLE_HTTP}：标准 MCP Streamable HTTP（如 aiforgis {@code /mcp}）；</li>
 *   <li>{@link McpTransportType#SSE}：经典 HTTP+SSE MCP Server（如 {@code /sse}）。</li>
 * </ul>
 */
@Component
public class SdkMcpClientFactory implements McpClientFactory {

    private static final Logger log = LoggerFactory.getLogger(SdkMcpClientFactory.class);

    public record EndpointParts(String baseUri, String endpointPath) {
    }

    @Override
    public McpClientSession create(McpServerConfig config) {
        String defaultPath = config.transport() == McpTransportType.SSE ? "/sse" : "/mcp";
        EndpointParts parts = splitEndpoint(config.endpointUrl(), defaultPath);
        Duration connectTimeout = Duration.ofSeconds(Math.min(config.timeoutSeconds(), 8));
        Duration requestTimeout = Duration.ofSeconds(config.timeoutSeconds());

        McpClientTransport transport;
        if (config.transport() == McpTransportType.SSE) {
            HttpClientSseClientTransport.Builder sseBuilder = HttpClientSseClientTransport.builder(parts.baseUri())
                    .sseEndpoint(parts.endpointPath())
                    .connectTimeout(connectTimeout);
            if (!config.headers().isEmpty()) {
                sseBuilder.customizeRequest(rb -> config.headers().forEach(rb::header));
            }
            transport = sseBuilder.build();
        } else {
            HttpClientStreamableHttpTransport.Builder httpBuilder = HttpClientStreamableHttpTransport.builder(parts.baseUri())
                    .endpoint(parts.endpointPath())
                    .openConnectionOnStartup(false)
                    .connectTimeout(connectTimeout);
            if (!config.headers().isEmpty()) {
                httpBuilder.customizeRequest(rb -> config.headers().forEach(rb::header));
            }
            transport = httpBuilder.build();
        }

        McpSyncClient syncClient = McpClient.sync(transport)
                .clientInfo(new McpSchema.Implementation("agent-harness", "0.1.0"))
                .requestTimeout(requestTimeout)
                .initializationTimeout(Duration.ofSeconds(Math.min(config.timeoutSeconds(), 10)))
                .build();

        return new SdkMcpClientSession(config.id(), syncClient);
    }

    /**
     * 将完整 URL（如 {@code http://127.0.0.1:8090/mcp}）拆分为 SDK 所需的 {@code (baseUri, endpointPath)}，
     * 防止把完整路径传给 {@code builder(baseUri)} 后被 SDK 重复拼成 {@code /mcp/mcp}。
     */
    public static EndpointParts splitEndpoint(String endpointUrl, String defaultPath) {
        URI uri = URI.create(endpointUrl.trim());
        String baseUri = uri.getScheme() + "://" + uri.getRawAuthority();
        String rawPath = uri.getRawPath();
        String path = (rawPath == null || rawPath.isBlank() || "/".equals(rawPath))
                ? defaultPath
                : rawPath;
        if (uri.getRawQuery() != null && !uri.getRawQuery().isBlank()) {
            path = path + "?" + uri.getRawQuery();
        }
        return new EndpointParts(baseUri, path);
    }

    private static final class SdkMcpClientSession implements McpClientSession {
        private final String serverId;
        private final McpSyncClient client;

        private SdkMcpClientSession(String serverId, McpSyncClient client) {
            this.serverId = serverId;
            this.client = client;
        }

        @Override
        public McpSchema.InitializeResult initialize() {
            return client.initialize();
        }

        @Override
        public List<McpSchema.Tool> listTools() {
            McpSchema.ServerCapabilities caps = client.getServerCapabilities();
            if (caps != null && caps.tools() == null) {
                return List.of();
            }
            McpSchema.ListToolsResult res = client.listTools();
            return res != null && res.tools() != null ? res.tools() : List.of();
        }

        @Override
        public McpSchema.CallToolResult callTool(String toolName, Map<String, Object> arguments) {
            Map<String, Object> safeArgs = arguments != null ? arguments : Map.of();
            return client.callTool(new McpSchema.CallToolRequest(toolName, safeArgs));
        }

        @Override
        public List<McpSchema.Resource> listResources() {
            McpSchema.ServerCapabilities caps = client.getServerCapabilities();
            if (caps != null && caps.resources() == null) {
                return List.of();
            }
            try {
                McpSchema.ListResourcesResult res = client.listResources();
                return res != null && res.resources() != null ? res.resources() : List.of();
            } catch (Exception ex) {
                log.debug("[MCP:{}] listResources 不可用或被跳过: {}", serverId, ex.getMessage());
                return List.of();
            }
        }

        @Override
        public List<McpSchema.ResourceTemplate> listResourceTemplates() {
            McpSchema.ServerCapabilities caps = client.getServerCapabilities();
            if (caps != null && caps.resources() == null) {
                return List.of();
            }
            try {
                McpSchema.ListResourceTemplatesResult res = client.listResourceTemplates();
                return res != null && res.resourceTemplates() != null ? res.resourceTemplates() : List.of();
            } catch (Exception ex) {
                log.debug("[MCP:{}] listResourceTemplates 不可用或被跳过: {}", serverId, ex.getMessage());
                return List.of();
            }
        }

        @Override
        public McpSchema.ReadResourceResult readResource(String uri) {
            return client.readResource(new McpSchema.ReadResourceRequest(uri));
        }

        @Override
        public void close() {
            try {
                client.closeGracefully();
            } catch (Exception ex) {
                try {
                    client.close();
                } catch (Exception ignored) {
                    // ignore close errors
                }
            }
        }
    }
}
