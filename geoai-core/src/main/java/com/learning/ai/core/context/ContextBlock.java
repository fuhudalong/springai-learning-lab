package com.learning.ai.core.context;

/**
 * 动态上下文注入块（通用值对象，替代原先硬编码的地图场景状态参数）。
 *
 * <p>由任意外挂 {@link ContextProvider}（如知识库目录、未来 MCP Resources、工作区摘要等）在每轮推理前动态产出，
 * 并由 {@link ContextProjector} 统一拼装进本轮 {@code UserMessage} 的 {@code <turn_context>} 中，
 * 保证 {@code SystemMessage} 永远纯静态以吃满大模型 Prompt Prefix KV Cache。</p>
 *
 * @param source   来源标识（如 {@code rag:kb}、{@code mcp:aiforgis}）
 * @param title    可选小节标题（为空时直接输出正文）
 * @param content  上下文正文内容
 * @param priority 排序优先级（越小越靠前）
 */
public record ContextBlock(
        String source,
        String title,
        String content,
        int priority
) {
    public static ContextBlock of(String source, String title, String content) {
        return new ContextBlock(source, title, content, 100);
    }

    public static ContextBlock of(String source, String content) {
        return new ContextBlock(source, null, content, 100);
    }

    public boolean isPresent() {
        return content != null && !content.isBlank();
    }
}
