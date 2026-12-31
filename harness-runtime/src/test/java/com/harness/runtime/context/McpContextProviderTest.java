package com.harness.runtime.context;

import com.harness.core.model.ContextBlock;
import com.harness.core.model.ContextRef;
import com.harness.core.model.mcp.McpResourceDescriptor;
import com.harness.core.model.mcp.McpResourceReadResult;
import com.harness.core.model.mcp.McpServerSummary;
import com.harness.core.spi.ContextProvider;
import com.harness.core.spi.McpCatalog;
import org.junit.jupiter.api.Test;
import org.springframework.beans.BeansException;
import org.springframework.beans.factory.ObjectProvider;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

class McpContextProviderTest {

    @Test
    void shouldReturnEmptyWhenNoConnectedServersAndNoRefs() {
        McpCatalog emptyCatalog = new McpCatalog() {
            @Override
            public List<McpServerSummary> listConnectedServers() {
                return List.of();
            }

            @Override
            public Optional<McpResourceReadResult> readResource(String serverId, String uri) {
                return Optional.empty();
            }

            @Override
            public Optional<McpResourceReadResult> readResourceByUri(String uri) {
                return Optional.empty();
            }
        };

        McpContextProvider ctxProvider = new McpContextProvider(fixedProvider(emptyCatalog));
        Optional<ContextBlock> block = ctxProvider.provide(new ContextProvider.Request("s1", "r1", "hello", List.of()));
        assertTrue(block.isEmpty());
    }

    @Test
    void shouldInjectConnectedServerOverviewAndPinnedMcpResourceContent() {
        McpCatalog catalog = new McpCatalog() {
            @Override
            public List<McpServerSummary> listConnectedServers() {
                return List.of(new McpServerSummary(
                        "aiforgis",
                        "aiforgis 三维 GIS",
                        "CONNECTED",
                        "三维地球标绘与观测服务",
                        "http://127.0.0.1:5174/?sceneId=default&embed=1",
                        12,
                        List.of(new McpResourceDescriptor("aiforgis", "gis://scenes", "gis-scenes", "场景列表", "", "application/json", false))
                ));
            }

            @Override
            public Optional<McpResourceReadResult> readResource(String serverId, String uri) {
                return Optional.empty();
            }

            @Override
            public Optional<McpResourceReadResult> readResourceByUri(String uri) {
                if ("aiforgis::gis://scene/default/summary".equals(uri)) {
                    return Optional.of(new McpResourceReadResult(
                            "aiforgis", "gis://scene/default/summary", "text/plain", "sceneId=default | revision=5", false, 28
                    ));
                }
                return Optional.empty();
            }
        };

        McpContextProvider ctxProvider = new McpContextProvider(fixedProvider(catalog));
        Optional<ContextBlock> block = ctxProvider.provide(new ContextProvider.Request(
                "s1", "r1", "看下当前场景",
                List.of(ContextRef.mcpResource("aiforgis::gis://scene/default/summary", "默认场景摘要"))
        ));

        assertTrue(block.isPresent());
        String content = block.get().content();
        assertTrue(content.contains("aiforgis"));
        assertTrue(content.contains("gis://scenes"));
        assertTrue(content.contains("sceneId=default | revision=5"));
    }

    private static <T> ObjectProvider<T> fixedProvider(T instance) {
        return new ObjectProvider<>() {
            @Override
            public T getObject(Object... args) throws BeansException {
                return instance;
            }

            @Override
            public T getIfAvailable() throws BeansException {
                return instance;
            }

            @Override
            public T getIfUnique() throws BeansException {
                return instance;
            }

            @Override
            public T getObject() throws BeansException {
                return instance;
            }
        };
    }
}
