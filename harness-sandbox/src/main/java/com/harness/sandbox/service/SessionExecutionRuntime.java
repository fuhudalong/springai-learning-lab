package com.harness.sandbox.service;

import com.harness.core.model.sandbox.EditResult;
import com.harness.core.model.sandbox.ExecuteResult;
import com.harness.core.model.sandbox.GrepMatch;
import com.harness.core.model.sandbox.LsEntry;
import com.harness.core.model.sandbox.ReadResult;
import com.harness.core.model.sandbox.SandboxStatus;
import com.harness.core.model.sandbox.WriteResult;
import com.harness.core.spi.ExecutionRuntime;
import com.harness.sandbox.config.SandboxProperties;
import com.harness.sandbox.docker.DockerSandboxProvider;
import com.harness.sandbox.local.LocalSandboxProvider;
import com.harness.sandbox.provider.SandboxProvider;
import com.harness.sandbox.workspace.LocalWorkspaceFileSystem;
import com.harness.sandbox.workspace.WorkspacePathGuard;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 统一会话执行运行时（实现 {@link ExecutionRuntime} SPI，对标 ba/host/execution/session_runtime.py）。
 *
 * <p>文件读写路由至 {@link LocalWorkspaceFileSystem}（毫秒级直接读写绑定挂载目录），
 * 命令执行路由至当前激活的 {@link SandboxProvider}（默认 {@code docker}，绝不静默降级）。</p>
 */
@Service
public class SessionExecutionRuntime implements ExecutionRuntime {

    private static final Logger log = LoggerFactory.getLogger(SessionExecutionRuntime.class);

    private final SandboxProperties properties;
    private final WorkspacePathGuard pathGuard;
    private final LocalWorkspaceFileSystem fileSystem;
    private final SandboxProvider activeProvider;

    public SessionExecutionRuntime(
            SandboxProperties properties,
            WorkspacePathGuard pathGuard,
            LocalWorkspaceFileSystem fileSystem,
            DockerSandboxProvider dockerProvider,
            LocalSandboxProvider localProvider
    ) {
        this.properties = properties;
        this.pathGuard = pathGuard;
        this.fileSystem = fileSystem;
        String mode = properties.getMode() != null ? properties.getMode().trim().toLowerCase(Locale.ROOT) : "docker";
        this.activeProvider = "local".equals(mode) ? localProvider : dockerProvider;
        log.info("[Sandbox] SessionExecutionRuntime 就绪 mode={} workspaceRoot={}",
                this.activeProvider.mode(), pathGuard.baseRoot());
    }

    @Override
    public String containerWorkspacePath() {
        return WorkspacePathGuard.CONTAINER_WORKSPACE;
    }

    @Override
    public SandboxStatus status() {
        boolean available = activeProvider.isAvailable();
        return new SandboxStatus(
                activeProvider.mode(),
                available,
                properties.getDocker().getImage(),
                properties.getDocker().getNetworkMode(),
                pathGuard.baseRoot().toString(),
                activeProvider.activeContainerCount(),
                activeProvider.availabilityDetail()
        );
    }

    @Override
    public ExecuteResult runCommand(
            String sessionId,
            String command,
            String cwd,
            Duration timeout,
            Map<String, String> env
    ) {
        return activeProvider.execute(sessionId, command, cwd, timeout, env);
    }

    @Override
    public ReadResult readFile(String sessionId, String path, int offset, int limit) {
        return fileSystem.readFile(sessionId, path, offset, limit);
    }

    @Override
    public WriteResult writeFile(String sessionId, String path, String content) {
        return fileSystem.writeFile(sessionId, path, content);
    }

    @Override
    public WriteResult writeBytes(String sessionId, String path, byte[] bytes) {
        return fileSystem.writeBytes(sessionId, path, bytes);
    }

    @Override
    public EditResult editFile(String sessionId, String path, String oldText, String newText) {
        return fileSystem.editFile(sessionId, path, oldText, newText);
    }

    @Override
    public List<LsEntry> listDirectory(String sessionId, String path) {
        return fileSystem.listDirectory(sessionId, path);
    }

    @Override
    public List<GrepMatch> grep(String sessionId, String pattern, String path, String includeGlob, int maxMatches) {
        return fileSystem.grep(sessionId, pattern, path, includeGlob, maxMatches);
    }

    @Override
    public void dropSession(String sessionId, boolean deleteWorkspaceFiles) {
        activeProvider.dropSession(sessionId);
        if (deleteWorkspaceFiles) {
            pathGuard.deleteSessionDirectory(sessionId);
        }
    }

    /** 定时巡检并回收空闲超时的沙盒容器（默认每 5 分钟检查一次，宿主机 workspace 文件完整保留） */
    @Scheduled(fixedDelay = 300_000L, initialDelay = 300_000L)
    public void reapIdleContainers() {
        int minutes = properties.getIdleTimeoutMinutes();
        if (minutes <= 0) {
            return;
        }
        int count = activeProvider.reapIdle(Duration.ofMinutes(minutes));
        if (count > 0) {
            log.info("[Sandbox] 本轮空闲巡检共回收 {} 个容器（工作区文件已保留）", count);
        }
    }

    @PreDestroy
    public void onShutdown() {
        log.info("[Sandbox] 关闭沙盒执行运行时 cleanupOnShutdown={}", properties.isCleanupOnShutdown());
        activeProvider.shutdown(properties.isCleanupOnShutdown());
    }
}
