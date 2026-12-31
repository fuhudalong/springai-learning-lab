package com.harness.core.model.tool;

/**
 * 已注册工具的完整视图（同时暴露内部运行时唯一名与给大模型看到的合规函数名）。
 *
 * <ul>
 *   <li>{@code runtimeName}：全局唯一路由名，格式为 {@code {provider}:{local}}（如 {@code aiforgis:plot_arrow}）；</li>
 *   <li>{@code llmName}：暴露给 OpenAI/DeepSeek/Qwen 兼容接口的合规函数名——内置工具保持短名（如 {@code updatePlan}），
 *       外部 MCP/第三方工具自动带双下划线命名空间（如 {@code aiforgis__plot_arrow}），彻底避免不同 MCP 撞名。</li>
 * </ul>
 */
public record RegisteredToolView(
        String runtimeName,
        String llmName,
        String providerName,
        String localName,
        boolean builtin,
        ToolSpec spec
) {
}
