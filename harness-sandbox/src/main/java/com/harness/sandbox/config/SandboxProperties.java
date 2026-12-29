package com.harness.sandbox.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.nio.file.Path;

/**
 * 沙盒执行引擎配置项（绑定 {@code harness.sandbox.*}）。
 *
 * <p>默认设计原则（对标 ba）：</p>
 * <ul>
 *   <li>{@code mode=docker}：默认强制走 Docker 容器隔离；Docker 未运行时明确 Fail-Fast 报错，绝不静默退回宿主机；</li>
 *   <li>{@code workspaceRoot}：默认落到纯 ASCII 路径 {@code ${user.home}/.harness/workspaces}，避开 Windows 中文目录挂载坑且不污染 Git 仓；</li>
 *   <li>{@code docker.networkMode=bridge}：默认允许容器内按需联网（如 {@code pip} / {@code curl}），可一键改为 {@code none} 彻底断网。</li>
 * </ul>
 */
@Component
@ConfigurationProperties(prefix = "harness.sandbox")
public class SandboxProperties {

    /** 运行模式：docker（默认生产/隔离模式）或 local（仅无 Docker 时显式开启的本地开发模式） */
    private String mode = "docker";

    /** 宿主机每会话工作区根目录 */
    private String workspaceRoot = Path.of(System.getProperty("user.home", "."), ".harness", "workspaces").toString();

    /** 单次命令执行默认超时时间（秒） */
    private int commandTimeoutSeconds = 120;

    /** 单次命令标准输出/错误最大捕获字节数（默认 64KB，防止刷屏撑爆上下文） */
    private int maxOutputBytes = 64 * 1024;

    /** 容器空闲超时自动回收分钟数（销毁容器但保留宿主机 workspace 文件） */
    private int idleTimeoutMinutes = 30;

    /** 进程优雅停机时是否自动清理所有受管沙盒容器 */
    private boolean cleanupOnShutdown = true;

    private Docker docker = new Docker();

    public String getMode() {
        return mode;
    }

    public void setMode(String mode) {
        this.mode = mode;
    }

    public String getWorkspaceRoot() {
        return workspaceRoot;
    }

    public void setWorkspaceRoot(String workspaceRoot) {
        this.workspaceRoot = workspaceRoot;
    }

    public int getCommandTimeoutSeconds() {
        return commandTimeoutSeconds;
    }

    public void setCommandTimeoutSeconds(int commandTimeoutSeconds) {
        this.commandTimeoutSeconds = commandTimeoutSeconds;
    }

    public int getMaxOutputBytes() {
        return maxOutputBytes;
    }

    public void setMaxOutputBytes(int maxOutputBytes) {
        this.maxOutputBytes = maxOutputBytes;
    }

    public int getIdleTimeoutMinutes() {
        return idleTimeoutMinutes;
    }

    public void setIdleTimeoutMinutes(int idleTimeoutMinutes) {
        this.idleTimeoutMinutes = idleTimeoutMinutes;
    }

    public boolean isCleanupOnShutdown() {
        return cleanupOnShutdown;
    }

    public void setCleanupOnShutdown(boolean cleanupOnShutdown) {
        this.cleanupOnShutdown = cleanupOnShutdown;
    }

    public Docker getDocker() {
        return docker;
    }

    public void setDocker(Docker docker) {
        this.docker = docker != null ? docker : new Docker();
    }

    public static class Docker {
        /** 可选 Docker Daemon 地址（为空时自动按 OS 选择 Windows npipe 或 Linux unix socket） */
        private String host = "";

        /** 沙盒基础镜像（默认 python:3.12-slim 零构建可用；也可构建并切换为 harness-sandbox:dev） */
        private String image = "python:3.12-slim";

        /** 本地不存在镜像时是否自动 docker pull */
        private boolean autoPull = true;

        /** 容器网络模式（默认 bridge 允许容器联网；改为 none 可彻底断网隔离） */
        private String networkMode = "bridge";

        /** 单容器内存上限（MB） */
        private long memoryLimitMb = 1024;

        /** 单容器 CPU 核数上限 */
        private double cpuLimit = 1.0;

        /** 单容器最大进程数上限（防 fork 炸弹） */
        private long pidsLimit = 128;

        public String getHost() {
            return host;
        }

        public void setHost(String host) {
            this.host = host;
        }

        public String getImage() {
            return image;
        }

        public void setImage(String image) {
            this.image = image;
        }

        public boolean isAutoPull() {
            return autoPull;
        }

        public void setAutoPull(boolean autoPull) {
            this.autoPull = autoPull;
        }

        public String getNetworkMode() {
            return networkMode;
        }

        public void setNetworkMode(String networkMode) {
            this.networkMode = networkMode;
        }

        public long getMemoryLimitMb() {
            return memoryLimitMb;
        }

        public void setMemoryLimitMb(long memoryLimitMb) {
            this.memoryLimitMb = memoryLimitMb;
        }

        public double getCpuLimit() {
            return cpuLimit;
        }

        public void setCpuLimit(double cpuLimit) {
            this.cpuLimit = cpuLimit;
        }

        public long getPidsLimit() {
            return pidsLimit;
        }

        public void setPidsLimit(long pidsLimit) {
            this.pidsLimit = pidsLimit;
        }
    }
}
