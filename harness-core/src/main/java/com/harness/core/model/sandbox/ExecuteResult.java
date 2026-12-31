package com.harness.core.model.sandbox;

/**
 * 沙盒命令执行结果（对标 ba/core/protocols/execution.py ExecuteResult）。
 *
 * @param output    合并后的标准输出与标准错误（已按字节上限截断并脱敏宿主路径）
 * @param exitCode  进程退出码（超时强制终止时为 -1）
 * @param truncated 输出是否因超出上限而被截断
 * @param timedOut  是否因超过单次执行超时被强制终止
 */
public record ExecuteResult(
        String output,
        int exitCode,
        boolean truncated,
        boolean timedOut
) {
    public ExecuteResult {
        output = output != null ? output : "";
    }

    public boolean isSuccess() {
        return !timedOut && exitCode == 0;
    }
}
