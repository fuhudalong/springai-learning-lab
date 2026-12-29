package com.harness.tools.registry;

import java.util.regex.Pattern;

/**
 * 双层工具命名空间转换器（对标 ba/host/tool_host/registry.py llm_visible_tool_name）。
 *
 * <h3>设计原则</h3>
 * <ul>
 *   <li><b>内部运行时唯一名（runtimeName）</b>：固定为 {@code {provider}:{local}}，用于内部路由、权限裁剪、审计和 MCPHub 隔离；</li>
 *   <li><b>大模型合规函数名（llmName）</b>：OpenAI/DeepSeek/Qwen 兼容接口普遍限制函数名字符集为 {@code [a-zA-Z0-9_-]+}：
 *     <ul>
 *       <li>内置提供方（{@code builtin=true}）直接暴露精简短名（如 {@code updatePlan}、{@code searchKnowledge}）；</li>
 *       <li>外部 MCP / 第三方提供方（{@code builtin=false}）自动映射为 {@code {sanitizedProvider}__{sanitizedLocal}}
 *           （如 {@code aiforgis__plot_arrow}），让不同 MCP Server 同名工具和平共存。</li>
 *     </ul>
 *   </li>
 * </ul>
 */
public final class ToolNameMapper {

    private static final Pattern NON_OPENAI_CHARS = Pattern.compile("[^a-zA-Z0-9_-]+");
    private static final Pattern MULTI_UNDERSCORE = Pattern.compile("_+");

    private ToolNameMapper() {
    }

    public static String normalizeLocalName(String providerName, String specName) {
        String safe = specName != null ? specName.trim() : "";
        String prefix = providerName + ":";
        if (safe.startsWith(prefix)) {
            return safe.substring(prefix.length()).trim();
        }
        return safe;
    }

    public static String toRuntimeName(String providerName, String localName) {
        return providerName.trim() + ":" + localName.trim();
    }

    public static String toLlmBaseName(String providerName, String localName, boolean builtin) {
        if (builtin) {
            return sanitizeFragment(localName);
        }
        return sanitizeFragment(providerName) + "__" + sanitizeFragment(localName);
    }

    public static String sanitizeFragment(String raw) {
        String trimmed = raw == null ? "" : raw.trim();
        String replaced = NON_OPENAI_CHARS.matcher(trimmed).replaceAll("_");
        String collapsed = MULTI_UNDERSCORE.matcher(replaced).replaceAll("_");
        String stripped = stripEdgeUnderscores(collapsed);
        return stripped.isEmpty() ? "x" : stripped;
    }

    private static String stripEdgeUnderscores(String s) {
        int start = 0;
        int end = s.length();
        while (start < end && s.charAt(start) == '_') {
            start++;
        }
        while (end > start && s.charAt(end - 1) == '_') {
            end--;
        }
        return s.substring(start, end);
    }
}
