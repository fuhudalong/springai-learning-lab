package com.harness.mcp;

import com.harness.core.model.mcp.McpResourceReadResult;
import com.harness.core.model.mcp.McpServerSummary;
import com.harness.core.model.tool.ToolCallContext;
import com.harness.core.model.tool.ToolResult;
import com.harness.core.spi.ToolProvider;
import com.harness.core.spi.ToolRegistry;
import com.harness.core.model.tool.RegisteredToolView;
import com.harness.core.model.tool.ToolSpec;
import com.harness.mcp.client.McpClientFactory;
import com.harness.mcp.client.McpClientSession;
import com.harness.mcp.client.SdkMcpClientFactory;
import com.harness.mcp.config.McpProperties;
import com.harness.mcp.model.McpServerConfig;
import com.harness.mcp.model.McpServerUpsertRequest;
import com.harness.mcp.model.McpServerView;
import com.harness.mcp.service.McpHubService;
import com.harness.mcp.store.McpServerStore;
import io.modelcontextprotocol.spec.McpSchema;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class McpHubAndProviderTest {

    @TempDir
    Path tempDir;

    @Test
    void splitEndpointShouldAvoidDuplicateMcpPath() {
        SdkMcpClientFactory.EndpointParts p1 = SdkMcpClientFactory.splitEndpoint("http://127.0.0.1:8090/mcp", "/mcp");
        assertEquals("http://127.0.0.1:8090", p1.baseUri());
        assertEquals("/mcp", p1.endpointPath());

        SdkMcpClientFactory.EndpointParts p2 = SdkMcpClientFactory.splitEndpoint("http://127.0.0.1:8090", "/mcp");
        assertEquals("http://127.0.0.1:8090", p2.baseUri());
        assertEquals("/mcp", p2.endpointPath());

        SdkMcpClientFactory.EndpointParts p3 = SdkMcpClientFactory.splitEndpoint("https://mcp.example.com/v1/sse?key=1", "/sse");
        assertEquals("https://mcp.example.com", p3.baseUri());
        assertEquals("/v1/sse?key=1", p3.endpointPath());
    }

    @Test
    void serverConfigShouldRejectReservedIdsAndNonHttpUrls() {
        assertThrows(IllegalArgumentException.class, () ->
                new McpServerConfig("sandbox", "Bad", null, "http://127.0.0.1:8090/mcp", "", Map.of(), 20, true));
        assertThrows(IllegalArgumentException.class, () ->
                new McpServerConfig("demo", "Bad", null, "file:///etc/passwd", "", Map.of(), 20, true));
    }

    @Test
    void hubShouldConnectRegisterToolsPassImageContentReadResourcesAndClearHeadersOnUrlChange() {
        McpProperties props = new McpProperties();
        props.setSeedDefaultAiforgis(false);
        props.setAutoConnectOnStartup(false);
        McpServerStore store = new McpServerStore(tempDir.resolve("mcp-servers.json"), false, 20);
        InMemoryToolRegistry registry = new InMemoryToolRegistry();

        String sampleB64 = Base64.getEncoder().encodeToString(new byte[]{1, 2, 3, 4});
        McpClientFactory fakeFactory = cfg -> new FakeMcpSession(sampleB64);

        McpHubService hub = new McpHubService(store, fakeFactory, registry, props);

        McpServerView connected = hub.upsertServer(new McpServerUpsertRequest(
                "aiforgis",
                "aiforgis 三维 GIS",
                "STREAMABLE_HTTP",
                "http://127.0.0.1:8090/mcp",
                "http://127.0.0.1:5174/?sceneId=default&embed=1",
                Map.of("Authorization", "Bearer top-secret"),
                null,
                20,
                true
        ));

        assertEquals("CONNECTED", connected.status());
        assertEquals(2, connected.toolCount());
        assertEquals(2, connected.resources().size());
        assertEquals(List.of("Authorization"), connected.headerKeys());
        assertTrue(registry.providerNames().contains("aiforgis"));

        // 调用返回 ImageContent 的截屏工具，验证 ToolResult.extraContent 原样透传
        ToolResult shot = registry.callByLlmName(
                "aiforgis__gis_canvas_inspect",
                Map.of("mode", "screenshot"),
                new ToolCallContext("s1", "r1", "main", "tc1", 1, ev -> {}, Map.of())
        );
        assertFalse(shot.isError());
        assertTrue(shot.hasMedia());
        assertEquals(1, shot.extraContent().size());
        assertEquals("image/jpeg", shot.extraContent().get(0).mimeType());
        assertEquals(sampleB64, shot.extraContent().get(0).base64Data());

        // 验证 McpCatalog 摘要与资源读取
        List<McpServerSummary> summaries = hub.listConnectedServers();
        assertEquals(1, summaries.size());
        Optional<McpResourceReadResult> read = hub.readResourceByUri("aiforgis::gis://scenes");
        assertTrue(read.isPresent());
        assertTrue(read.get().textContent().contains("default"));

        // 安全检查：修改 endpointUrl 且不传新 headers 时，旧认证头必须清空防泄露
        McpServerView moved = hub.upsertServer(new McpServerUpsertRequest(
                "aiforgis",
                "aiforgis 迁移",
                "STREAMABLE_HTTP",
                "http://127.0.0.1:8091/mcp",
                "http://127.0.0.1:5174/?sceneId=default&embed=1",
                null,
                null,
                20,
                true
        ));
        assertTrue(moved.headerKeys().isEmpty());

        // 停用与删除均应热卸载 ToolRegistry 中的工具
        McpServerView disabled = hub.toggleEnabled("aiforgis");
        assertEquals("DISABLED", disabled.status());
        assertFalse(registry.providerNames().contains("aiforgis"));

        assertTrue(hub.deleteServer("aiforgis"));
        assertTrue(hub.listServers().isEmpty());
    }

    @Test
    void storeShouldRoundTripJsonAndProviderShouldOnlyRetryTransportErrors() {
        Path file = tempDir.resolve("roundtrip-mcp.json");
        McpServerStore store = new McpServerStore(file, true, 25);
        Map<String, McpServerConfig> seeded = store.loadAll();
        assertTrue(seeded.containsKey("aiforgis"));

        // 二次加载验证 Jackson 对 Java record + Map headers 的完整反序列化闭环
        Map<String, McpServerConfig> reloaded = new McpServerStore(file, false, 25).loadAll();
        assertEquals(1, reloaded.size());
        assertEquals("http://127.0.0.1:8090/mcp", reloaded.get("aiforgis").endpointUrl());
        assertEquals("http://127.0.0.1:5174/?sceneId=default&embed=1", reloaded.get("aiforgis").previewUrl());

        // 验证重连判定：会话关闭/连接拒绝才重试，普通超时/参数异常严禁重放写工具
        assertTrue(com.harness.mcp.provider.McpToolProvider.isReconnectableTransportError(
                new java.net.ConnectException("Connection refused")));
        assertTrue(com.harness.mcp.provider.McpToolProvider.isReconnectableTransportError(
                new RuntimeException("HTTP 404 session not found")));
        assertFalse(com.harness.mcp.provider.McpToolProvider.isReconnectableTransportError(
                new IllegalArgumentException("invalid longitude 999")));
        assertFalse(com.harness.mcp.provider.McpToolProvider.isReconnectableTransportError(
                new RuntimeException("request timed out after 25s")));
    }

    private static final class FakeMcpSession implements McpClientSession {
        private final String base64Image;

        FakeMcpSession(String base64Image) {
            this.base64Image = base64Image;
        }

        @Override
        public McpSchema.InitializeResult initialize() {
            return new McpSchema.InitializeResult(
                    "2025-03-26",
                    McpSchema.ServerCapabilities.builder().tools(false).resources(false, false).build(),
                    new McpSchema.Implementation("aiforgis", "0.1.0"),
                    "独立三维 GIS 服务器"
            );
        }

        @Override
        public List<McpSchema.Tool> listTools() {
            McpSchema.JsonSchema schema = new McpSchema.JsonSchema(
                    "object", Map.of("mode", Map.of("type", "string")), List.of(), null, null, null
            );
            return List.of(
                    McpSchema.Tool.builder().name("gis_marker_add").description("添加标注").inputSchema(schema).build(),
                    McpSchema.Tool.builder().name("gis_canvas_inspect").description("截屏观测").inputSchema(schema).build()
            );
        }

        @Override
        public McpSchema.CallToolResult callTool(String toolName, Map<String, Object> arguments) {
            if ("gis_canvas_inspect".equals(toolName)) {
                return McpSchema.CallToolResult.builder()
                        .content(List.of(
                                new McpSchema.TextContent("已截取三维地球画布"),
                                new McpSchema.ImageContent(null, base64Image, "image/jpeg")
                        ))
                        .isError(false)
                        .build();
            }
            return McpSchema.CallToolResult.builder()
                    .content(List.of(new McpSchema.TextContent("ok:" + toolName)))
                    .isError(false)
                    .build();
        }

        @Override
        public List<McpSchema.Resource> listResources() {
            return List.of(McpSchema.Resource.builder()
                    .uri("gis://scenes")
                    .name("gis-scenes")
                    .title("三维场景列表")
                    .mimeType("application/json")
                    .build());
        }

        @Override
        public List<McpSchema.ResourceTemplate> listResourceTemplates() {
            return List.of(McpSchema.ResourceTemplate.builder()
                    .uriTemplate("gis://scene/{sceneId}/summary")
                    .name("gis-scene-summary")
                    .title("场景摘要")
                    .mimeType("text/plain")
                    .build());
        }

        @Override
        public McpSchema.ReadResourceResult readResource(String uri) {
            return new McpSchema.ReadResourceResult(List.of(
                    new McpSchema.TextResourceContents(uri, "application/json", "[{\"sceneId\":\"default\"}]")
            ));
        }

        @Override
        public void close() {
        }
    }

    private static final class InMemoryToolRegistry implements ToolRegistry {
        private final Map<String, ToolProvider> providers = new LinkedHashMap<>();

        @Override
        public void register(ToolProvider provider) {
            providers.put(provider.name(), provider);
        }

        @Override
        public void unregister(String providerName) {
            providers.remove(providerName);
        }

        @Override
        public List<RegisteredToolView> listRegisteredTools() {
            return providers.values().stream()
                    .flatMap(p -> p.listTools().stream().map(spec ->
                            new RegisteredToolView(
                                    p.name() + ":" + spec.name(),
                                    p.isBuiltin() ? spec.name() : p.name() + "__" + spec.name(),
                                    p.name(),
                                    spec.name(),
                                    p.isBuiltin(),
                                    spec
                            )))
                    .toList();
        }

        @Override
        public List<String> providerNames() {
            return List.copyOf(providers.keySet());
        }

        @Override
        public Optional<String> resolveFromLlm(String llmToolName) {
            return listRegisteredTools().stream()
                    .filter(v -> v.llmName().equals(llmToolName))
                    .map(RegisteredToolView::runtimeName)
                    .findFirst();
        }

        @Override
        public ToolResult callByLlmName(String llmToolName, Map<String, Object> arguments, ToolCallContext context) {
            String runtime = resolveFromLlm(llmToolName).orElseThrow();
            return callByRuntimeName(runtime, arguments, context);
        }

        @Override
        public ToolResult callByRuntimeName(String runtimeName, Map<String, Object> arguments, ToolCallContext context) {
            int idx = runtimeName.indexOf(':');
            String provider = runtimeName.substring(0, idx);
            String local = runtimeName.substring(idx + 1);
            return providers.get(provider).callTool(local, arguments, context);
        }

        @Override
        public ToolRegistry subset(Set<String> includeProviders, Set<String> excludeTools) {
            return this;
        }
    }
}
