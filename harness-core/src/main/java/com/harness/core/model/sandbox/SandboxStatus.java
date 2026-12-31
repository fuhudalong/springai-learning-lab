package com.harness.core.model.sandbox;

/**
 * 沙盒运行时状态视图（供健康检查、控制面展示与 ContextProvider 感知环境）。
 */
public record SandboxStatus(
        String mode,
        boolean available,
        String image,
        String networkMode,
        String workspaceRoot,
        int activeContainers,
        String detail
) {
}
