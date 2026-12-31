package com.harness.mcp.service;

import com.harness.core.model.mcp.McpResourceDescriptor;
import com.harness.core.model.mcp.McpResourceReadResult;
import com.harness.core.model.mcp.McpServerSummary;
import com.harness.core.model.tool.RegisteredToolView;
import com.harness.core.spi.McpCatalog;
import com.harness.core.spi.ToolRegistry;
import com.harness.mcp.client.McpClientFactory;
import com.harness.mcp.client.McpClientSession;
import com.harness.mcp.config.McpProperties;
import com.harness.mcp.model.McpConnectionStatus;
import com.harness.mcp.model.McpServerConfig;
import com.harness.mcp.model.McpServerUpsertRequest;
import com.harness.mcp.model.McpServerView;
import com.harness.mcp.model.McpTransportType;
import com.harness.mcp.provider.McpToolProvider;
import com.harness.mcp.store.McpServerStore;
import io.modelcontextprotocol.spec.McpSchema;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 通用 MCPHub 客户端中枢服务（实现 {@link McpCatalog}，零特定业务领域耦合）。
 *
 * <h3>核心数据流</h3>
 * <ol>
 *   <li>加载本地持久化的 MCP 服务器清单（{@link McpServerStore}）；</li>
 *   <li>按需通过 {@link McpClientFactory} 发起 Streamable HTTP / SSE 握手，拉取 {@code tools} 与 {@code resources}；</li>
 *   <li>将每个已连接服务器封装为 {@link McpToolProvider} 热注册进全局 {@link ToolRegistry}（自动按 {@code serverId__tool} 命名空间隔离）；</li>
 *   <li>对外实现 {@link McpCatalog}，供 {@code runtime/context/McpContextProvider} 注入轻量能力摘要与读取用户 {@code @} 固定的资源。</li>
 * </ol>
 */
@Service
public class McpHubService implements McpCatalog {

    private static final Logger log = LoggerFactory.getLogger(McpHubService.class);

    private final McpServerStore store;
    private final McpClientFactory clientFactory;
    private final ToolRegistry toolRegistry;
    private final McpProperties properties;

    /** 按注册顺序保存全部服务器运行时状态 */
    private final Map<String, ManagedServer> servers = new ConcurrentHashMap<>();
    private final List<String> serverOrder = new ArrayList<>();

    public McpHubService(
            McpServerStore store,
            McpClientFactory clientFactory,
            ToolRegistry toolRegistry,
            McpProperties properties
    ) {
        this.store = store;
        this.clientFactory = clientFactory;
        this.toolRegistry = toolRegistry;
        this.properties = properties;
        loadInitialConfigs();
    }

    private synchronized void loadInitialConfigs() {
        Map<String, McpServerConfig> loaded = store.loadAll();
        servers.clear();
        serverOrder.clear();
        for (McpServerConfig cfg : loaded.values()) {
            servers.put(cfg.id(), new ManagedServer(cfg));
            serverOrder.add(cfg.id());
        }
    }

    /**
     * 应用启动就绪后在后台虚拟线程异步连接已启用的 MCP Server，绝不阻塞主进程启动。
     */
    @EventListener(ApplicationReadyEvent.class)
    public void onApplicationReady() {
        if (!properties.isAutoConnectOnStartup()) {
            return;
        }
        List<String> ids;
        synchronized (this) {
            ids = List.copyOf(serverOrder);
        }
        for (String id : ids) {
            ManagedServer managed = servers.get(id);
            if (managed != null && managed.config.enabled()) {
                Thread.startVirtualThread(() -> connectInternal(managed, true));
            }
        }
    }

    public List<McpServerView> listServers() {
        List<String> ids;
        synchronized (this) {
            ids = List.copyOf(serverOrder);
        }
        List<McpServerView> views = new ArrayList<>(ids.size());
        for (String id : ids) {
            ManagedServer managed = servers.get(id);
            if (managed != null) {
                views.add(toView(managed));
            }
        }
        return views;
    }

    public McpServerView upsertServer(McpServerUpsertRequest req) {
        if (req == null) {
            throw new IllegalArgumentException("请求体不能为空");
        }
        String normalizedId = req.id() != null ? req.id().trim().toLowerCase() : "";
        ManagedServer existing = servers.get(normalizedId);

        // 【P0 安全纪律，对齐 ModelRouter】修改 endpointUrl 且未传新 headers 时，强制清空旧认证头防密钥外泄
        Map<String, String> effectiveHeaders = resolveHeaders(req, existing);
        int timeoutSec = req.timeoutSeconds() != null ? req.timeoutSeconds() : properties.getDefaultTimeoutSeconds();
        boolean enabled = req.enabled() == null ? (existing == null || existing.config.enabled()) : req.enabled();

        McpServerConfig nextConfig = new McpServerConfig(
                normalizedId,
                req.displayName(),
                McpTransportType.fromString(req.transport()),
                req.endpointUrl(),
                req.previewUrl(),
                effectiveHeaders,
                timeoutSec,
                enabled
        );

        ManagedServer managed;
        synchronized (this) {
            if (existing != null) {
                existing.config = nextConfig;
                managed = existing;
            } else {
                managed = new ManagedServer(nextConfig);
                servers.put(nextConfig.id(), managed);
                serverOrder.add(nextConfig.id());
            }
            persistAllLocked();
        }

        // 网络断开与重连一律放在全局锁之外执行，避免慢 I/O 阻塞其他接口读取 listServers()
        if (nextConfig.enabled()) {
            connectInternal(managed, false);
        } else {
            disconnectInternal(managed, false);
            managed.status = McpConnectionStatus.DISABLED;
            managed.lastError = null;
        }
        return toView(managed);
    }

    public McpServerView toggleEnabled(String serverId) {
        ManagedServer managed = requireManaged(serverId);
        McpServerConfig prev = managed.config;
        McpServerConfig toggled = new McpServerConfig(
                prev.id(),
                prev.displayName(),
                prev.transport(),
                prev.endpointUrl(),
                prev.previewUrl(),
                prev.headers(),
                prev.timeoutSeconds(),
                !prev.enabled()
        );
        synchronized (this) {
            managed.config = toggled;
            persistAllLocked();
        }
        if (toggled.enabled()) {
            connectInternal(managed, false);
        } else {
            disconnectInternal(managed, false);
            managed.status = McpConnectionStatus.DISABLED;
            managed.lastError = null;
        }
        return toView(managed);
    }

    public McpServerView reconnect(String serverId) {
        ManagedServer managed = requireManaged(serverId);
        if (!managed.config.enabled()) {
            McpServerConfig prev = managed.config;
            synchronized (this) {
                managed.config = new McpServerConfig(
                        prev.id(), prev.displayName(), prev.transport(), prev.endpointUrl(),
                        prev.previewUrl(), prev.headers(), prev.timeoutSeconds(), true
                );
                persistAllLocked();
            }
        }
        connectInternal(managed, false);
        return toView(managed);
    }

    public boolean deleteServer(String serverId) {
        String key = normalizeId(serverId);
        ManagedServer removed;
        synchronized (this) {
            removed = servers.remove(key);
            if (removed == null) {
                return false;
            }
            serverOrder.remove(key);
            persistAllLocked();
        }
        disconnectInternal(removed, false);
        return true;
    }

    @Override
    public List<McpServerSummary> listConnectedServers() {
        List<String> ids;
        synchronized (this) {
            ids = List.copyOf(serverOrder);
        }
        List<McpServerSummary> out = new ArrayList<>();
        for (String id : ids) {
            ManagedServer m = servers.get(id);
            if (m != null && m.status == McpConnectionStatus.CONNECTED) {
                out.add(new McpServerSummary(
                        m.config.id(),
                        m.config.displayName(),
                        m.status.name(),
                        m.instructions,
                        m.config.previewUrl(),
                        m.mcpTools.size(),
                        m.resources
                ));
            }
        }
        return out;
    }

    @Override
    public Optional<McpResourceReadResult> readResource(String serverId, String uri) {
        if (serverId == null || serverId.isBlank() || uri == null || uri.isBlank()) {
            return Optional.empty();
        }
        ManagedServer managed = servers.get(normalizeId(serverId));
        if (managed == null || managed.status != McpConnectionStatus.CONNECTED || managed.session == null) {
            return Optional.empty();
        }
        return Optional.ofNullable(doReadResource(managed, uri.trim()));
    }

    @Override
    public Optional<McpResourceReadResult> readResourceByUri(String uri) {
        if (uri == null || uri.isBlank()) {
            return Optional.empty();
        }
        String trimmed = uri.trim();
        // 支持 "serverId::uri" 显式路由格式
        int sep = trimmed.indexOf("::");
        if (sep > 0 && sep + 2 < trimmed.length()) {
            String sid = trimmed.substring(0, sep).trim();
            String realUri = trimmed.substring(sep + 2).trim();
            return readResource(sid, realUri);
        }

        // 先按已声明的静态资源 / URI scheme 匹配，再遍历所有已连接服务器
        List<ManagedServer> connected = new ArrayList<>();
        synchronized (this) {
            for (String id : serverOrder) {
                ManagedServer m = servers.get(id);
                if (m != null && m.status == McpConnectionStatus.CONNECTED && m.session != null) {
                    connected.add(m);
                }
            }
        }
        for (ManagedServer m : connected) {
            if (matchesAnyResource(m.resources, trimmed)) {
                McpResourceReadResult res = doReadResource(m, trimmed);
                if (res != null) {
                    return Optional.of(res);
                }
            }
        }
        for (ManagedServer m : connected) {
            McpResourceReadResult res = doReadResource(m, trimmed);
            if (res != null) {
                return Optional.of(res);
            }
        }
        return Optional.empty();
    }

    @PreDestroy
    public void shutdown() {
        for (ManagedServer m : servers.values()) {
            disconnectInternal(m, true);
        }
    }

    private void connectInternal(ManagedServer managed, boolean quietOnFail) {
        synchronized (managed) {
            disconnectInternal(managed, true);
            McpServerConfig cfg = managed.config;
            try {
                McpClientSession session = clientFactory.create(cfg);
                McpSchema.InitializeResult init = session.initialize();
                List<McpSchema.Tool> tools = session.listTools();
                List<McpResourceDescriptor> resources = collectResources(cfg.id(), session);

                managed.session = session;
                managed.serverName = (init != null && init.serverInfo() != null && init.serverInfo().name() != null)
                        ? init.serverInfo().name()
                        : cfg.id();
                managed.serverVersion = (init != null && init.serverInfo() != null && init.serverInfo().version() != null)
                        ? init.serverInfo().version()
                        : "";
                managed.instructions = (init != null && init.instructions() != null) ? init.instructions() : "";
                managed.mcpTools = List.copyOf(tools);
                managed.resources = List.copyOf(resources);
                managed.status = McpConnectionStatus.CONNECTED;
                managed.lastError = null;
                managed.lastConnectedAt = OffsetDateTime.now();

                // 原子热替换进全局 ToolRegistry（单把写锁内完成，避免先 unregister 再 register 造成并发运行空窗）
                if (!tools.isEmpty()) {
                    McpToolProvider provider = new McpToolProvider(
                            cfg.id(),
                            tools,
                            () -> managed.session,
                            () -> connectInternal(managed, true)
                    );
                    toolRegistry.replace(provider);
                } else {
                    toolRegistry.unregister(cfg.id());
                }
                log.info("[MCP:{}] 连接成功 ({} v{}), 注册工具 {} 个, 发现资源 {} 个",
                        cfg.id(), managed.serverName, managed.serverVersion, tools.size(), resources.size());
            } catch (Exception ex) {
                String msg = friendlyConnectError(cfg, ex);
                managed.session = null;
                managed.mcpTools = List.of();
                managed.resources = List.of();
                managed.status = quietOnFail ? McpConnectionStatus.DISCONNECTED : McpConnectionStatus.ERROR;
                managed.lastError = msg;
                toolRegistry.unregister(cfg.id());
                if (quietOnFail) {
                    log.info("[MCP:{}] 启动自动连接跳过（服务可能尚未启动）：{}", cfg.id(), msg);
                } else {
                    log.warn("[MCP:{}] 连接失败：{}", cfg.id(), msg);
                }
            }
        }
    }

    private void disconnectInternal(ManagedServer managed, boolean keepStatus) {
        synchronized (managed) {
            McpClientSession old = managed.session;
            managed.session = null;
            if (old != null) {
                try {
                    old.close();
                } catch (Exception ignored) {
                    // ignore close errors
                }
            }
            toolRegistry.unregister(managed.config.id());
            managed.mcpTools = List.of();
            managed.resources = List.of();
            if (!keepStatus) {
                managed.status = managed.config.enabled()
                        ? McpConnectionStatus.DISCONNECTED
                        : McpConnectionStatus.DISABLED;
            }
        }
    }

    private McpResourceReadResult doReadResource(ManagedServer managed, String uri) {
        try {
            McpClientSession session = managed.session;
            if (session == null) {
                return null;
            }
            McpSchema.ReadResourceResult result = session.readResource(uri);
            if (result == null || result.contents() == null || result.contents().isEmpty()) {
                return new McpResourceReadResult(managed.config.id(), uri, "text/plain", "", false, 0);
            }
            StringBuilder textOut = new StringBuilder();
            String mimeType = "text/plain";
            boolean binary = false;
            int totalBytes = 0;

            for (McpSchema.ResourceContents rc : result.contents()) {
                if (rc instanceof McpSchema.TextResourceContents trc) {
                    if (trc.mimeType() != null && !trc.mimeType().isBlank()) {
                        mimeType = trc.mimeType();
                    }
                    String text = trc.text() != null ? trc.text() : "";
                    if (!textOut.isEmpty()) {
                        textOut.append("\n---\n");
                    }
                    textOut.append(text);
                    totalBytes += text.length();
                } else if (rc instanceof McpSchema.BlobResourceContents brc) {
                    binary = true;
                    if (brc.mimeType() != null && !brc.mimeType().isBlank()) {
                        mimeType = brc.mimeType();
                    }
                    int len = brc.blob() != null ? brc.blob().length() : 0;
                    totalBytes += len;
                    if (!textOut.isEmpty()) {
                        textOut.append('\n');
                    }
                    textOut.append("[二进制内容，mime=").append(mimeType).append("，Base64 长度=").append(len).append("]");
                }
            }
            return new McpResourceReadResult(managed.config.id(), uri, mimeType, textOut.toString(), binary, totalBytes);
        } catch (Exception ex) {
            log.warn("[MCP:{}] 读取资源 {} 失败: {}", managed.config.id(), uri, ex.getMessage());
            return null;
        }
    }

    private static List<McpResourceDescriptor> collectResources(String serverId, McpClientSession session) {
        List<McpResourceDescriptor> list = new ArrayList<>();
        for (McpSchema.Resource r : session.listResources()) {
            if (r != null && r.uri() != null) {
                list.add(new McpResourceDescriptor(
                        serverId, r.uri(), r.name(), r.title(), r.description(), r.mimeType(), false
                ));
            }
        }
        for (McpSchema.ResourceTemplate t : session.listResourceTemplates()) {
            if (t != null && t.uriTemplate() != null) {
                list.add(new McpResourceDescriptor(
                        serverId, t.uriTemplate(), t.name(), t.title(), t.description(), t.mimeType(), true
                ));
            }
        }
        return list;
    }

    private static boolean matchesAnyResource(List<McpResourceDescriptor> resources, String targetUri) {
        for (McpResourceDescriptor r : resources) {
            if (r.uri().equals(targetUri)) {
                return true;
            }
            if (r.template()) {
                int schemeEnd = r.uri().indexOf("://");
                if (schemeEnd > 0) {
                    String prefix = r.uri().substring(0, schemeEnd + 3);
                    if (targetUri.startsWith(prefix)) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private McpServerView toView(ManagedServer managed) {
        McpServerConfig cfg = managed.config;
        Map<String, String> localToLlm = new LinkedHashMap<>();
        for (RegisteredToolView v : toolRegistry.listRegisteredTools()) {
            if (cfg.id().equals(v.providerName())) {
                localToLlm.put(v.localName(), v.llmName());
            }
        }
        List<McpServerView.McpToolInfo> toolInfos = managed.mcpTools.stream()
                .map(t -> new McpServerView.McpToolInfo(
                        t.name(),
                        localToLlm.getOrDefault(t.name(), cfg.id() + "__" + t.name()),
                        (t.title() != null && !t.title().isBlank()) ? t.title() : t.name(),
                        t.description() != null ? t.description() : ""
                ))
                .toList();

        return new McpServerView(
                cfg.id(),
                cfg.displayName(),
                cfg.transport().name(),
                cfg.endpointUrl(),
                cfg.previewUrl(),
                List.copyOf(cfg.headers().keySet()),
                cfg.timeoutSeconds(),
                cfg.enabled(),
                managed.status.name(),
                managed.lastError,
                managed.serverName,
                managed.serverVersion,
                managed.instructions,
                toolInfos.size(),
                toolInfos,
                managed.resources,
                managed.lastConnectedAt
        );
    }

    private Map<String, String> resolveHeaders(McpServerUpsertRequest req, ManagedServer existing) {
        if (Boolean.TRUE.equals(req.clearHeaders())) {
            return Map.of();
        }
        if (req.headers() != null && !req.headers().isEmpty()) {
            return req.headers();
        }
        if (existing == null) {
            return Map.of();
        }
        String newUrl = req.endpointUrl() != null ? req.endpointUrl().trim() : "";
        if (!newUrl.equals(existing.config.endpointUrl())) {
            log.warn("[MCP:{}] endpointUrl 已变更（{} -> {}），自动清空原认证 Header 防泄露",
                    existing.config.id(), existing.config.endpointUrl(), newUrl);
            return Map.of();
        }
        return existing.config.headers();
    }

    private void persistAllLocked() {
        Map<String, McpServerConfig> ordered = new LinkedHashMap<>();
        for (String id : serverOrder) {
            ManagedServer m = servers.get(id);
            if (m != null) {
                ordered.put(id, m.config);
            }
        }
        store.saveAll(ordered);
    }

    private ManagedServer requireManaged(String serverId) {
        ManagedServer m = servers.get(normalizeId(serverId));
        if (m == null) {
            throw new IllegalArgumentException("未找到 MCP 服务器：" + serverId);
        }
        return m;
    }

    private static String normalizeId(String serverId) {
        return serverId == null ? "" : serverId.trim().toLowerCase();
    }

    private static String friendlyConnectError(McpServerConfig cfg, Exception ex) {
        String raw = ex.getMessage();
        Throwable cause = ex.getCause();
        while (cause != null && (raw == null || raw.isBlank())) {
            raw = cause.getMessage();
            cause = cause.getCause();
        }
        if (raw == null || raw.isBlank()) {
            raw = ex.getClass().getSimpleName();
        }
        if (raw.contains("Connection refused") || raw.contains("ConnectException")) {
            return "无法连接到 " + cfg.endpointUrl() + "（目标服务可能尚未启动）";
        }
        return raw.length() > 220 ? raw.substring(0, 220) + "..." : raw;
    }

    private static final class ManagedServer {
        volatile McpServerConfig config;
        volatile McpClientSession session;
        volatile McpConnectionStatus status;
        volatile String lastError;
        volatile String serverName = "";
        volatile String serverVersion = "";
        volatile String instructions = "";
        volatile List<McpSchema.Tool> mcpTools = List.of();
        volatile List<McpResourceDescriptor> resources = List.of();
        volatile OffsetDateTime lastConnectedAt;

        ManagedServer(McpServerConfig config) {
            this.config = config;
            this.status = config.enabled() ? McpConnectionStatus.DISCONNECTED : McpConnectionStatus.DISABLED;
        }
    }
}
