package com.harness.mcp.model;

import java.net.URI;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 持久化存储的单个 MCP 服务器配置记录（零特定业务耦合）。
 */
public record McpServerConfig(
        String id,
        String displayName,
        McpTransportType transport,
        String endpointUrl,
        String previewUrl,
        Map<String, String> headers,
        int timeoutSeconds,
        boolean enabled
) {
    private static final Pattern ID_PATTERN = Pattern.compile("^[a-z0-9][a-z0-9_-]{0,47}$");
    private static final Set<String> RESERVED_PROVIDER_IDS = Set.of("builtin", "knowledge", "sandbox");

    public McpServerConfig {
        if (id == null || id.isBlank()) {
            throw new IllegalArgumentException("MCP 服务器 ID 不能为空");
        }
        id = id.trim().toLowerCase();
        if (!ID_PATTERN.matcher(id).matches()) {
            throw new IllegalArgumentException("MCP 服务器 ID 仅允许小写字母、数字、短横线或下划线（1~48 位）：" + id);
        }
        if (RESERVED_PROVIDER_IDS.contains(id)) {
            throw new IllegalArgumentException("MCP 服务器 ID 不能使用内置保留名：" + id);
        }
        displayName = (displayName == null || displayName.isBlank()) ? id : displayName.trim();
        transport = transport != null ? transport : McpTransportType.STREAMABLE_HTTP;
        endpointUrl = validateHttpUrl("endpointUrl", endpointUrl, true);
        previewUrl = validateHttpUrl("previewUrl", previewUrl, false);
        timeoutSeconds = Math.max(5, Math.min(timeoutSeconds <= 0 ? 25 : timeoutSeconds, 120));

        Map<String, String> cleanHeaders = new LinkedHashMap<>();
        if (headers != null) {
            for (Map.Entry<String, String> e : headers.entrySet()) {
                if (e.getKey() != null && !e.getKey().isBlank() && e.getValue() != null && !e.getValue().isBlank()) {
                    cleanHeaders.put(e.getKey().trim(), e.getValue().trim());
                }
            }
        }
        headers = Map.copyOf(cleanHeaders);
    }

    private static String validateHttpUrl(String fieldName, String raw, boolean required) {
        if (raw == null || raw.isBlank()) {
            if (required) {
                throw new IllegalArgumentException(fieldName + " 不能为空");
            }
            return "";
        }
        String trimmed = raw.trim();
        URI uri;
        try {
            uri = URI.create(trimmed);
        } catch (Exception ex) {
            throw new IllegalArgumentException(fieldName + " 不是合法 URL：" + trimmed);
        }
        String scheme = uri.getScheme() != null ? uri.getScheme().toLowerCase() : "";
        if (!"http".equals(scheme) && !"https".equals(scheme)) {
            throw new IllegalArgumentException(fieldName + " 只允许 http:// 或 https:// 协议：" + trimmed);
        }
        if (uri.getHost() == null || uri.getHost().isBlank()) {
            throw new IllegalArgumentException(fieldName + " 缺少主机名：" + trimmed);
        }
        return trimmed;
    }
}
