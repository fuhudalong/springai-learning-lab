package com.harness.sandbox.provider;

import com.harness.core.model.sandbox.ExecuteResult;

import java.time.Duration;
import java.util.Map;

/**
 * 内部沙盒命令执行提供方接口（对标 ba/host/sandbox/protocol.py SandboxProvider）。
 *
 * <p>目前有两个实现：{@code DockerSandboxProvider}（标准生产隔离模式，基于 docker-java）与
 * {@code LocalSandboxProvider}（仅无 Docker 时显式开启的开发模式）。</p>
 */
public interface SandboxProvider {

    String mode();

    boolean isAvailable();

    String availabilityDetail();

    int activeContainerCount();

    ExecuteResult execute(
            String sessionId,
            String command,
            String cwd,
            Duration timeout,
            Map<String, String> env
    );

    void dropSession(String sessionId);

    int reapIdle(Duration idleThreshold);

    void shutdown(boolean cleanupContainers);
}
