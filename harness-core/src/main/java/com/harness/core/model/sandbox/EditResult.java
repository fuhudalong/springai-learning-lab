package com.harness.core.model.sandbox;

/**
 * 工作区文件精准替换结果。
 */
public record EditResult(
        String displayPath,
        int replacements
) {
}
