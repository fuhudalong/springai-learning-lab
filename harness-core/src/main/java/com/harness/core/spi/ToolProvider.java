package com.harness.core.spi;

import com.harness.core.model.tool.ToolCallContext;
import com.harness.core.model.tool.ToolResult;
import com.harness.core.model.tool.ToolSpec;

import java.util.List;
import java.util.Map;

/**
 * 插件化工具提供方 SPI（对标 ba/core/protocols/tool_host.py ToolProvider，也是未来 MCPHub 的核心扩展口）。
 *
 * <p>每个能力域实现一个 {@code ToolProvider} 并注册到 {@link ToolRegistry}：</p>
 * <ul>
 *   <li>{@code builtin}：任务规划等通用元工具；</li>
 *   <li>{@code knowledge}：独立 RAG 知识库检索；</li>
 *   <li>{@code sandbox}：后续 Docker 沙盒（bash / readFile / writeFile / listFiles）；</li>
 *   <li>{@code aiforgis / github / ...}：后续任意动态挂载的远程 MCP Server（MCPHub 模式）。</li>
 * </ul>
 */
public interface ToolProvider {

    /** 提供方全局唯一名称（建议英文小写短横线，如 builtin、knowledge、sandbox、aiforgis） */
    String name();

    /**
     * 是否属于 Harness 原生内置提供方：
     * - {@code true}：向大模型暴露无前缀短名（如 {@code updatePlan}、{@code searchKnowledge}）；
     * - {@code false}（默认）：外部/MCP 提供方，向大模型自动加命名空间前缀 {@code {provider}__{tool}} 防撞名。
     */
    default boolean isBuiltin() {
        return false;
    }

    /** 列出本提供方当前开放的全部工具规格（可动态变化，如 MCP 热刷新） */
    List<ToolSpec> listTools();

    /**
     * 执行本提供方名下的单个工具。
     *
     * @param localToolName 本提供方内部的本地工具名（不含 provider 前缀）
     * @param arguments     已反序列化后的 JSON 参数字典（非 null）
     * @param context       本次运行的上下文快照
     */
    ToolResult callTool(String localToolName, Map<String, Object> arguments, ToolCallContext context);
}
