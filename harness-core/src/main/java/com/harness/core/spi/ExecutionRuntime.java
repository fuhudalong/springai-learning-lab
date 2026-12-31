package com.harness.core.spi;

import com.harness.core.model.sandbox.SandboxStatus;

/**
 * 统一执行运行时 SPI（组合命令执行、工作区文件系统与会话容器生命周期管理，
 * 对标 ba/core/protocols/execution.py ExecutionRuntime）。
 */
public interface ExecutionRuntime extends CommandRunner, FileSystem {

    /** 容器内挂载的标准工作目录路径（模型视角固定为 /workspace） */
    String containerWorkspacePath();

    /** 查询当前沙盒运行时健康状态与配置摘要 */
    SandboxStatus status();

    /**
     * 释放指定会话的沙盒容器资源。
     *
     * @param sessionId            会话 ID
     * @param deleteWorkspaceFiles 是否同时删除宿主机工作区目录（空闲回收为 false，删除会话为 true）
     */
    void dropSession(String sessionId, boolean deleteWorkspaceFiles);
}
