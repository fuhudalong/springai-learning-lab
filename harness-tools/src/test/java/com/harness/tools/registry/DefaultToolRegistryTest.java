package com.harness.tools.registry;

import com.harness.core.model.AgentEvent;
import com.harness.core.model.tool.ToolCallContext;
import com.harness.core.model.tool.ToolResult;
import com.harness.core.model.tool.ToolSpec;
import com.harness.core.spi.ToolProvider;
import com.harness.core.spi.ToolRegistry;
import com.harness.tools.builtin.PlanToolProvider;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 自研 ToolRegistry（MCPHub 底座）单元测试：
 * 1. 内置无前缀短名 vs 外部 MCP 双下划线命名空间；
 * 2. 两台不同外部 MCP Server 暴露同名工具时的零冲突路由；
 * 3. 热插拔 register / replace / unregister；
 * 4. subset(includeProviders, excludeTools) 最小权限裁剪；
 * 5. PlanToolProvider 无状态单例调用并通过 ToolCallContext 发射事件。
 */
class DefaultToolRegistryTest {

    private static ToolProvider fakeMcpProvider(String providerName, String... toolNames) {
        List<ToolSpec> specs = new ArrayList<>();
        for (String name : toolNames) {
            specs.add(ToolSpec.of(name, name, "MCP tool " + name, ToolSpec.EMPTY_OBJECT_SCHEMA));
        }
        return new ToolProvider() {
            @Override
            public String name() {
                return providerName;
            }

            @Override
            public boolean isBuiltin() {
                return false;
            }

            @Override
            public List<ToolSpec> listTools() {
                return specs;
            }

            @Override
            public ToolResult callTool(String localToolName, Map<String, Object> arguments, ToolCallContext context) {
                return ToolResult.ok("executed:" + providerName + ":" + localToolName + ":" + arguments.getOrDefault("q", ""));
            }
        };
    }

    @Test
    void mapsBuiltinShortNamesAndNamespacesExternalMcpServersWithoutCollisions() {
        DefaultToolRegistry registry = new DefaultToolRegistry(List.of(
                new PlanToolProvider(),
                fakeMcpProvider("aiforgis", "search", "plot.arrow"),
                fakeMcpProvider("github", "search", "create_issue")
        ));

        assertEquals(5, registry.size());
        assertEquals(List.of("builtin", "aiforgis", "github"), registry.providerNames());

        // 内置工具直接暴露短名，外部 MCP 自动转 {provider}__{sanitizedLocal}
        assertEquals("builtin:updatePlan", registry.resolveFromLlm("updatePlan").orElseThrow());
        assertEquals("aiforgis:search", registry.resolveFromLlm("aiforgis__search").orElseThrow());
        assertEquals("aiforgis:plot.arrow", registry.resolveFromLlm("aiforgis__plot_arrow").orElseThrow());
        assertEquals("github:search", registry.resolveFromLlm("github__search").orElseThrow());

        // 同名 "search" 在两个不同 MCP Server 下各自独立精准路由
        ToolResult gisRes = registry.callByLlmName("aiforgis__search", Map.of("q", "南京"), null);
        ToolResult ghRes = registry.callByLlmName("github__search", Map.of("q", "harness"), null);
        assertFalse(gisRes.isError());
        assertEquals("executed:aiforgis:search:南京", gisRes.output());
        assertEquals("executed:github:search:harness", ghRes.output());
    }

    @Test
    void supportsHotSwapReplaceUnregisterAndFailsFastOnDuplicateProvider() {
        DefaultToolRegistry registry = new DefaultToolRegistry();
        registry.register(fakeMcpProvider("aiforgis", "plot_marker"));

        assertThrows(ToolConflictException.class, () -> registry.register(fakeMcpProvider("aiforgis", "other")));

        // 热替换刷新工具清单
        registry.replace(fakeMcpProvider("aiforgis", "plot_marker", "capture_screenshot"));
        assertEquals(2, registry.size());
        assertTrue(registry.resolveFromLlm("aiforgis__capture_screenshot").isPresent());

        // 热卸载断开 MCP
        registry.unregister("aiforgis");
        assertEquals(0, registry.size());
        assertTrue(registry.resolveFromLlm("aiforgis__plot_marker").isEmpty());
    }

    @Test
    void supportsSubsetFilteringByProviderAndExcludedTools() {
        DefaultToolRegistry registry = new DefaultToolRegistry(List.of(
                new PlanToolProvider(),
                fakeMcpProvider("aiforgis", "plot_marker", "clear_all"),
                fakeMcpProvider("github", "create_issue")
        ));

        ToolRegistry child = registry.subset(Set.of("aiforgis"), Set.of("aiforgis:clear_all"));
        assertEquals(1, child.size());
        assertTrue(child.resolveFromLlm("aiforgis__plot_marker").isPresent());
        assertTrue(child.resolveFromLlm("aiforgis__clear_all").isEmpty());
        assertTrue(child.resolveFromLlm("github__create_issue").isEmpty());
    }

    @Test
    void executesStatelessPlanToolProviderAndEmitsPlanUpdateEvent() {
        DefaultToolRegistry registry = new DefaultToolRegistry(List.of(new PlanToolProvider()));
        List<AgentEvent> emitted = new ArrayList<>();
        ToolCallContext ctx = new ToolCallContext("s-1", "r-1", "main", "tc-1", 1, emitted::add, Map.of());

        ToolResult res = registry.callByLlmName(
                "updatePlan",
                Map.of("steps", List.of(
                        Map.of("title", "准备环境", "status", "done"),
                        Map.of("title", "执行测试", "status", "in_progress")
                )),
                ctx
        );

        assertFalse(res.isError());
        assertTrue(res.output().contains("1/2"));
        assertEquals(1, emitted.size());
        assertEquals("plan_update", emitted.get(0).type());
        assertTrue(emitted.get(0).result().contains("准备环境"));
    }
}
