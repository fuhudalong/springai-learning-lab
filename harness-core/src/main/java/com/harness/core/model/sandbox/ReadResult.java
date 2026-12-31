package com.harness.core.model.sandbox;

/**
 * 工作区文本文件分页读取结果（对标 ba/core/protocols/execution.py ReadResult）。
 */
public record ReadResult(
        String displayPath,
        String content,
        int startLine,
        int endLine,
        int totalLines,
        boolean truncated
) {
    public ReadResult {
        displayPath = displayPath != null ? displayPath : "";
        content = content != null ? content : "";
    }
}
