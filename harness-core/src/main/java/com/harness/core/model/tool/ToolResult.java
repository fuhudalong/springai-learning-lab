package com.harness.core.model.tool;

import java.util.List;
import java.util.Map;

/**
 * 统一工具执行结果（对标 ba/core/runtime/types.py ToolResult）。
 *
 * <h3>相较旧版裸 String 返回值的 3 大升级</h3>
 * <ol>
 *   <li><b>显式错误标志 {@code isError}</b>：护栏、重试和评测模块无需再用正则猜字符串里有没有“失败”；</li>
 *   <li><b>结构化元数据 {@code metadata}</b>：可携带耗时、退出码、召回条数、来源 MCP 节点等可观测字段；</li>
 *   <li><b>原生多模态附件 {@code extraContent}</b>：为后续外部 MCP（如 aiforgis 截屏）返回 Base64 图片预留标准通道。</li>
 * </ol>
 */
public record ToolResult(
        String output,
        boolean isError,
        Map<String, Object> metadata,
        List<MediaContent> extraContent
) {
    /** 多模态媒体内容块（例如 MCP ImageContent 返回的 JPEG/PNG Base64） */
    public record MediaContent(
            String mimeType,
            String base64Data,
            String label
    ) {
    }

    public ToolResult {
        output = output != null ? output : "";
        metadata = metadata != null ? Map.copyOf(metadata) : Map.of();
        extraContent = extraContent != null ? List.copyOf(extraContent) : List.of();
    }

    public static ToolResult ok(String output) {
        return new ToolResult(output, false, Map.of(), List.of());
    }

    public static ToolResult ok(String output, Map<String, Object> metadata) {
        return new ToolResult(output, false, metadata, List.of());
    }

    public static ToolResult error(String errorMessage) {
        return new ToolResult(errorMessage, true, Map.of(), List.of());
    }

    public static ToolResult withMedia(String output, List<MediaContent> media) {
        return new ToolResult(output, false, Map.of(), media);
    }

    public boolean hasMedia() {
        return !extraContent.isEmpty();
    }

    public ToolResult withOutput(String nextOutput) {
        return new ToolResult(nextOutput, isError, metadata, extraContent);
    }
}
