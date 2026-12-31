package com.harness.core.model.sandbox;

/**
 * 工作区文件写入结果（仅暴露沙盒展示路径，严禁泄露宿主绝对路径）。
 */
public record WriteResult(
        String displayPath,
        long bytesWritten
) {
}
