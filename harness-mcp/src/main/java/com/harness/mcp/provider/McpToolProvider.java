package com.harness.mcp.provider;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.harness.core.model.tool.ToolCallContext;
import com.harness.core.model.tool.ToolResult;
import com.harness.core.model.tool.ToolSpec;
import com.harness.core.spi.ToolProvider;
import com.harness.mcp.client.McpClientSession;
import io.modelcontextprotocol.spec.McpSchema;
import io.modelcontextprotocol.spec.McpTransportSessionClosedException;
import io.modelcontextprotocol.spec.McpTransportSessionNotFoundException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.ConnectException;
import java.nio.channels.ClosedChannelException;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * 远程 MCP Server 工具适配器（实现 {@link ToolProvider}，无缝接入 {@code DefaultToolRegistry}）。
 *
 * <h3>核心职责</h3>
 * <ol>
 *   <li>将 MCP {@link McpSchema.Tool}（含 JSON Schema）转换为 Harness 原生 {@link ToolSpec}；</li>
 *   <li>{@link #isBuiltin()} 返回 {@code false}，由注册表自动加命名空间前缀 {@code {serverId}__{toolName}} 防撞名；</li>
 *   <li>透传 {@link McpSchema.TextContent}、{@link McpSchema.ImageContent}（→ {@link ToolResult.MediaContent}）
 *       与 {@link McpSchema.EmbeddedResource}，完整保留多模态图像回流能力；</li>
 *   <li>遇到远端重启导致的会话失效时，自动触发一次无感重连并重试。</li>
 * </ol>
 */
public class McpToolProvider implements ToolProvider {

    private static final Logger log = LoggerFactory.getLogger(McpToolProvider.class);
    private static final ObjectMapper SCHEMA_MAPPER = new ObjectMapper()
            .setSerializationInclusion(JsonInclude.Include.NON_NULL);

    private final String serverId;
    private final List<ToolSpec> toolSpecs;
    private final Supplier<McpClientSession> sessionSupplier;
    private final Runnable reconnectTrigger;

    public McpToolProvider(
            String serverId,
            List<McpSchema.Tool> mcpTools,
            Supplier<McpClientSession> sessionSupplier,
            Runnable reconnectTrigger
    ) {
        this.serverId = serverId;
        this.toolSpecs = convertSpecs(mcpTools);
        this.sessionSupplier = sessionSupplier;
        this.reconnectTrigger = reconnectTrigger;
    }

    @Override
    public String name() {
        return serverId;
    }

    @Override
    public boolean isBuiltin() {
        return false;
    }

    @Override
    public List<ToolSpec> listTools() {
        return toolSpecs;
    }

    @Override
    public ToolResult callTool(String localToolName, Map<String, Object> arguments, ToolCallContext context) {
        Map<String, Object> safeArgs = arguments != null ? arguments : Map.of();
        try {
            McpClientSession session = sessionSupplier.get();
            if (session == null) {
                return ToolResult.error("MCP 服务器 [" + serverId + "] 当前未连接，请先在「MCP 工具」面板中点击重连。");
            }
            McpSchema.CallToolResult callResult = session.callTool(localToolName, safeArgs);
            return toToolResult(localToolName, callResult);
        } catch (Exception firstEx) {
            // 仅在明确属于会话过期或连接断开错误时自动重连重试一次；超时与业务错误严禁盲目重试以防写操作工具重复生效
            if (reconnectTrigger != null && isReconnectableTransportError(firstEx)) {
                log.warn("[MCP:{}] 调用 {} 遇到会话失效/断连（{}），尝试自动重连并重试一次",
                        serverId, localToolName, firstEx.getMessage());
                try {
                    reconnectTrigger.run();
                    McpClientSession refreshed = sessionSupplier.get();
                    if (refreshed != null) {
                        McpSchema.CallToolResult retryResult = refreshed.callTool(localToolName, safeArgs);
                        return toToolResult(localToolName, retryResult);
                    }
                } catch (Exception retryEx) {
                    String errMsg = retryEx.getMessage() != null ? retryEx.getMessage() : retryEx.getClass().getSimpleName();
                    return ToolResult.error("MCP 工具 [" + serverId + ":" + localToolName + "] 重连重试仍失败：" + errMsg);
                }
            }
            String errMsg = firstEx.getMessage() != null ? firstEx.getMessage() : firstEx.getClass().getSimpleName();
            return ToolResult.error("MCP 工具 [" + serverId + ":" + localToolName + "] 调用失败：" + errMsg);
        }
    }

    public static boolean isReconnectableTransportError(Throwable ex) {
        Throwable cur = ex;
        while (cur != null) {
            if (cur instanceof McpTransportSessionNotFoundException
                    || cur instanceof McpTransportSessionClosedException
                    || cur instanceof ConnectException
                    || cur instanceof ClosedChannelException) {
                return true;
            }
            String msg = cur.getMessage();
            if (msg != null) {
                String lower = msg.toLowerCase();
                if (lower.contains("session not found")
                        || lower.contains("session closed")
                        || lower.contains("connection reset")
                        || lower.contains("connection closed")
                        || lower.contains("broken pipe")) {
                    return true;
                }
            }
            cur = cur.getCause();
        }
        return false;
    }

    private ToolResult toToolResult(String localToolName, McpSchema.CallToolResult callResult) {
        if (callResult == null) {
            return ToolResult.ok("");
        }
        boolean isError = Boolean.TRUE.equals(callResult.isError());
        StringBuilder textOut = new StringBuilder();
        List<ToolResult.MediaContent> mediaList = new ArrayList<>();

        List<McpSchema.Content> contents = callResult.content() != null ? callResult.content() : List.of();
        for (McpSchema.Content item : contents) {
            if (item instanceof McpSchema.TextContent tc) {
                if (tc.text() != null && !tc.text().isBlank()) {
                    if (!textOut.isEmpty()) {
                        textOut.append('\n');
                    }
                    textOut.append(tc.text());
                }
            } else if (item instanceof McpSchema.ImageContent ic) {
                if (ic.data() != null && !ic.data().isBlank()) {
                    String mime = (ic.mimeType() != null && !ic.mimeType().isBlank()) ? ic.mimeType() : "image/jpeg";
                    mediaList.add(new ToolResult.MediaContent(mime, ic.data(), serverId + ":" + localToolName));
                }
            } else if (item instanceof McpSchema.EmbeddedResource er) {
                McpSchema.ResourceContents rc = er.resource();
                if (rc instanceof McpSchema.TextResourceContents trc && trc.text() != null) {
                    if (!textOut.isEmpty()) {
                        textOut.append('\n');
                    }
                    textOut.append(trc.text());
                } else if (rc instanceof McpSchema.BlobResourceContents brc && brc.blob() != null) {
                    String mime = brc.mimeType() != null ? brc.mimeType() : "application/octet-stream";
                    if (mime.startsWith("image/")) {
                        mediaList.add(new ToolResult.MediaContent(mime, brc.blob(), brc.uri()));
                    } else {
                        if (!textOut.isEmpty()) {
                            textOut.append('\n');
                        }
                        textOut.append("[二进制资源 ").append(brc.uri()).append(" (").append(mime).append(")]");
                    }
                }
            }
        }

        if (textOut.isEmpty() && !mediaList.isEmpty()) {
            textOut.append("MCP 工具 ").append(localToolName).append(" 已返回 ")
                    .append(mediaList.size()).append(" 张图像附件。");
        }

        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("mcpServer", serverId);
        meta.put("mcpTool", localToolName);
        if (!mediaList.isEmpty()) {
            meta.put("mediaCount", mediaList.size());
        }
        return new ToolResult(textOut.toString(), isError, meta, mediaList);
    }

    private static List<ToolSpec> convertSpecs(List<McpSchema.Tool> mcpTools) {
        if (mcpTools == null || mcpTools.isEmpty()) {
            return List.of();
        }
        List<ToolSpec> specs = new ArrayList<>(mcpTools.size());
        for (McpSchema.Tool tool : mcpTools) {
            if (tool == null || tool.name() == null || tool.name().isBlank()) {
                continue;
            }
            String displayName = (tool.title() != null && !tool.title().isBlank()) ? tool.title() : tool.name();
            String description = tool.description() != null ? tool.description() : "";
            String schemaJson = serializeInputSchema(tool.inputSchema());
            specs.add(ToolSpec.of(tool.name(), displayName, description, schemaJson));
        }
        return List.copyOf(specs);
    }

    static String serializeInputSchema(McpSchema.JsonSchema schema) {
        if (schema == null) {
            return ToolSpec.EMPTY_OBJECT_SCHEMA;
        }
        try {
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("type", (schema.type() != null && !schema.type().isBlank()) ? schema.type() : "object");
            map.put("properties", schema.properties() != null ? schema.properties() : Map.of());
            if (schema.required() != null && !schema.required().isEmpty()) {
                map.put("required", schema.required());
            }
            if (schema.additionalProperties() != null) {
                map.put("additionalProperties", schema.additionalProperties());
            }
            if (schema.defs() != null && !schema.defs().isEmpty()) {
                map.put("$defs", schema.defs());
            }
            if (schema.definitions() != null && !schema.definitions().isEmpty()) {
                map.put("definitions", schema.definitions());
            }
            return SCHEMA_MAPPER.writeValueAsString(map);
        } catch (Exception ex) {
            return ToolSpec.EMPTY_OBJECT_SCHEMA;
        }
    }
}
