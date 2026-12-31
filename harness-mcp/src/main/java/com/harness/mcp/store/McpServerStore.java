package com.harness.mcp.store;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.harness.mcp.config.McpProperties;
import com.harness.mcp.model.McpServerConfig;
import com.harness.mcp.model.McpTransportType;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 本地 JSON 持久化仓库（类似 Claude / Cursor / ba 的 {@code mcp-servers.json}）。
 *
 * <p>采用独立配置文件而非强制修改 PostgreSQL 表结构，确保 {@code ddl-auto: validate} 零侵入启动，
 * 且首次运行时可自动预置本地 {@code aiforgis} MCP Server 条目。</p>
 */
@Component
public class McpServerStore {

    private static final Logger log = LoggerFactory.getLogger(McpServerStore.class);
    private static final ObjectMapper MAPPER = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);
    private static final TypeReference<List<McpServerConfig>> LIST_TYPE = new TypeReference<>() {};

    private final Path configFile;
    private final boolean seedDefaultAiforgis;
    private final int defaultTimeoutSeconds;

    @Autowired
    public McpServerStore(McpProperties properties) {
        this(
                Path.of(properties.getConfigPath()).toAbsolutePath().normalize(),
                properties.isSeedDefaultAiforgis(),
                properties.getDefaultTimeoutSeconds()
        );
    }

    public McpServerStore(Path configFile, boolean seedDefaultAiforgis, int defaultTimeoutSeconds) {
        this.configFile = configFile;
        this.seedDefaultAiforgis = seedDefaultAiforgis;
        this.defaultTimeoutSeconds = Math.max(5, defaultTimeoutSeconds);
    }

    public synchronized Map<String, McpServerConfig> loadAll() {
        Map<String, McpServerConfig> result = new LinkedHashMap<>();
        if (!Files.exists(configFile)) {
            if (seedDefaultAiforgis) {
                McpServerConfig aiforgis = defaultAiforgisPreset(defaultTimeoutSeconds);
                result.put(aiforgis.id(), aiforgis);
                saveAll(result);
            }
            return result;
        }
        try {
            String raw = Files.readString(configFile);
            if (raw == null || raw.isBlank()) {
                return result;
            }
            List<McpServerConfig> list = MAPPER.readValue(raw, LIST_TYPE);
            if (list != null) {
                for (McpServerConfig cfg : list) {
                    if (cfg != null) {
                        result.put(cfg.id(), cfg);
                    }
                }
            }
        } catch (Exception ex) {
            log.warn("[MCP] 读取配置文件 {} 失败，已降级为空清单: {}", configFile, ex.getMessage());
        }
        return result;
    }

    public synchronized void saveAll(Map<String, McpServerConfig> configs) {
        try {
            Path parent = configFile.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Path tmp = configFile.resolveSibling(configFile.getFileName() + ".tmp");
            MAPPER.writeValue(tmp.toFile(), new ArrayList<>(configs.values()));
            try {
                Files.move(tmp, configFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException ex) {
                Files.move(tmp, configFile, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException ex) {
            log.error("[MCP] 持久化配置 {} 失败: {}", configFile, ex.getMessage());
            throw new IllegalStateException("保存 MCP 配置失败：" + ex.getMessage(), ex);
        }
    }

    public static McpServerConfig defaultAiforgisPreset(int timeoutSeconds) {
        return new McpServerConfig(
                "aiforgis",
                "aiforgis 三维 GIS 工作台",
                McpTransportType.STREAMABLE_HTTP,
                "http://127.0.0.1:8090/mcp",
                "http://127.0.0.1:5174/?sceneId=default&embed=1",
                Map.of(),
                timeoutSeconds,
                true
        );
    }
}
