package com.harness.core.spi;

import com.harness.core.model.tool.RegisteredToolView;
import com.harness.core.model.tool.ToolCallContext;
import com.harness.core.model.tool.ToolResult;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * 统一工具注册表 SPI（对标 ba/core/protocols/tool_host.py ToolRegistry，承担 MCPHub 动态聚合与双命名空间路由）。
 *
 * <h3>核心职责</h3>
 * <ol>
 *   <li><b>动态热插拔</b>：{@link #register} / {@link #unregister} 支持运行期按需增删 MCP Server 而不重启；</li>
 *   <li><b>双命名空间映射</b>：内部以 {@code provider:local} 唯一路由，对外以合规 {@code llmName} 喂给大模型；</li>
 *   <li><b>最小权限裁剪</b>：{@link #subset} 按提供方白名单与工具黑名单生成不可变子视图（供子智能体与多角色隔离）。</li>
 * </ol>
 */
public interface ToolRegistry {

    /** 注册一个工具提供方（若提供方名或工具名冲突立刻 Fail-Fast 抛异常） */
    void register(ToolProvider provider);

    /** 原子热替换指定提供方（默认实现兼容旧实现，DefaultToolRegistry 在单把写锁内无空窗完成替换） */
    default void replace(ToolProvider provider) {
        if (provider == null || provider.name() == null || provider.name().isBlank()) {
            throw new IllegalArgumentException("ToolProvider 及 provider.name() 不能为空");
        }
        unregister(provider.name());
        register(provider);
    }

    /** 热卸载指定名称的工具提供方（例如断开某台外部 MCP Server） */
    void unregister(String providerName);

    /** 返回当前全部已注册工具的完整视图（保持注册顺序） */
    List<RegisteredToolView> listRegisteredTools();

    /** 返回当前已注册的全部提供方名称 */
    List<String> providerNames();

    /** 根据大模型回调的 llmToolName 反查内部唯一的 runtimeName（provider:local） */
    Optional<String> resolveFromLlm(String llmToolName);

    /** 通过大模型看到的名称（llmName）直接路由执行工具 */
    ToolResult callByLlmName(String llmToolName, Map<String, Object> arguments, ToolCallContext context);

    /** 通过内部唯一运行时名（runtimeName = provider:local）直接执行工具 */
    ToolResult callByRuntimeName(String runtimeName, Map<String, Object> arguments, ToolCallContext context);

    /**
     * 生成裁剪后的只读子注册表（不修改原注册表，天然支持主/子智能体最小权限分配）。
     *
     * @param includeProviders 允许包含的 provider 集合；为空/null 表示包含全部已注册 provider
     * @param excludeTools     要排除的工具名集合（兼容传 runtimeName 或 llmName）
     */
    ToolRegistry subset(Set<String> includeProviders, Set<String> excludeTools);

    /** 当前可见工具总数 */
    default int size() {
        return listRegisteredTools().size();
    }
}
