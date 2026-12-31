package com.harness.runtime.context;

import com.harness.core.model.ContextBlock;
import com.harness.core.model.ContextRef;
import com.harness.core.model.mcp.McpResourceDescriptor;
import com.harness.core.model.mcp.McpResourceReadResult;
import com.harness.core.model.mcp.McpServerSummary;
import com.harness.core.spi.ContextProvider;
import com.harness.core.spi.McpCatalog;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Optional;

/**
 * 外部 MCP 能力与资源动态上下文切片提供者（归位至 harness-runtime/context，只依赖 core.spi.McpCatalog）。
 *
 * <h3>注入策略（零无关 Token 浪费）</h3>
 * <ol>
 *   <li>当没有任何已连接 MCP Server 且无 {@code mcp_resource} 引用时，返回 {@link Optional#empty()}；</li>
 *   <li>已连接 MCP Server 时，注入紧凑的服务器说明（{@code instructions}）、工具数与只读资源清单；</li>
 *   <li>用户通过 {@code ContextRef(kind="mcp_resource")} 显式引用外部资源时，实时读取并内联其最新内容（安全截断）。</li>
 * </ol>
 */
@Component
public class McpContextProvider implements ContextProvider {

    private static final int MAX_RESOURCE_CHARS = 3_000;

    private final ObjectProvider<McpCatalog> mcpCatalogProvider;

    public McpContextProvider(ObjectProvider<McpCatalog> mcpCatalogProvider) {
        this.mcpCatalogProvider = mcpCatalogProvider;
    }

    @Override
    public Optional<ContextBlock> provide(Request request) {
        McpCatalog catalog = mcpCatalogProvider != null ? mcpCatalogProvider.getIfAvailable() : null;
        if (catalog == null) {
            return Optional.empty();
        }
        List<McpServerSummary> connected = catalog.listConnectedServers();
        List<ContextRef> pinnedResources = request != null ? request.refsOfKind(ContextRef.KIND_MCP_RESOURCE) : List.of();
        if (connected.isEmpty() && pinnedResources.isEmpty()) {
            return Optional.empty();
        }

        StringBuilder sb = new StringBuilder("<mcp_context>\n");
        if (!connected.isEmpty()) {
            sb.append("当前已接入以下外部 MCP 服务器（对应工具已带「服务器ID__」前缀注册，可直接调用）：\n");
            for (McpServerSummary s : connected) {
                sb.append("- [").append(escapeTag(s.id())).append("] ")
                        .append(escapeTag(s.displayName()))
                        .append("（工具数=").append(s.toolCount()).append("）");
                if (!s.instructions().isBlank()) {
                    sb.append("：").append(escapeTag(s.instructions()));
                }
                sb.append('\n');
                if (!s.resources().isEmpty()) {
                    sb.append("  可用只读资源：");
                    for (int i = 0; i < s.resources().size(); i++) {
                        McpResourceDescriptor r = s.resources().get(i);
                        if (i > 0) {
                            sb.append(" | ");
                        }
                        sb.append(escapeTag(r.uri()));
                    }
                    sb.append('\n');
                }
            }
        }

        if (!pinnedResources.isEmpty()) {
            sb.append("\n用户本轮显式引用的外部 MCP 资源实时内容：\n");
            for (ContextRef ref : pinnedResources) {
                Optional<McpResourceReadResult> readOpt = catalog.readResourceByUri(ref.target());
                if (readOpt.isPresent()) {
                    McpResourceReadResult res = readOpt.get();
                    sb.append("### ").append(escapeTag(ref.label())).append(" (").append(escapeTag(res.uri())).append(")\n");
                    sb.append(escapeTag(truncate(res.textContent(), MAX_RESOURCE_CHARS))).append("\n\n");
                } else {
                    sb.append("### ").append(escapeTag(ref.label()))
                            .append("：暂无法读取（对应 MCP 服务器可能未连接或资源 URI 不可用）\n");
                }
            }
        }

        sb.append("</mcp_context>");
        return Optional.of(new ContextBlock("mcp:catalog", null, sb.toString(), 35));
    }

    private static String truncate(String raw, int maxChars) {
        if (raw == null || raw.length() <= maxChars) {
            return raw == null ? "" : raw;
        }
        return raw.substring(0, maxChars) + "\n...[资源内容已截断，共省略 " + (raw.length() - maxChars) + " 字符]";
    }

    private static String escapeTag(String raw) {
        return raw == null ? "" : raw.replace("<", "&lt;").replace(">", "&gt;");
    }
}
