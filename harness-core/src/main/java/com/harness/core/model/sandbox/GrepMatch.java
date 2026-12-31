package com.harness.core.model.sandbox;

/**
 * 工作区文本搜索命中条目（对标 ba/core/protocols/execution.py GrepMatch）。
 */
public record GrepMatch(
        String displayPath,
        int lineNumber,
        String line
) {
}
