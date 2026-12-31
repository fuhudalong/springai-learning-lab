package com.harness.sandbox.docker;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.async.ResultCallback;
import com.github.dockerjava.api.command.CreateContainerResponse;
import com.github.dockerjava.api.command.ExecCreateCmd;
import com.github.dockerjava.api.command.ExecCreateCmdResponse;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.command.InspectExecResponse;
import com.github.dockerjava.api.exception.NotFoundException;
import com.github.dockerjava.api.model.AccessMode;
import com.github.dockerjava.api.model.Bind;
import com.github.dockerjava.api.model.Capability;
import com.github.dockerjava.api.model.Frame;
import com.github.dockerjava.api.model.HostConfig;
import com.github.dockerjava.api.model.PullResponseItem;
import com.github.dockerjava.api.model.Volume;
import com.harness.core.model.sandbox.ExecuteResult;
import com.harness.sandbox.config.SandboxProperties;
import com.harness.sandbox.provider.SandboxProvider;
import com.harness.sandbox.workspace.WorkspacePathGuard;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 基于 {@code docker-java} 的按会话懒创建隔离容器沙盒（对标 ba/host/sandbox/docker.py + docker_exec.py）。
 *
 * <h3>核心生命周期</h3>
 * <ol>
 *   <li><b>按会话懒建 &amp; 多轮复用</b>：同一会话首次调用 {@code Bash} 时创建常驻容器（{@code sleep infinity}），
 *       后续命令直接走 {@code docker exec} 毫秒级复用同一容器（保留临时安装包与 {@code /tmp} 状态）；</li>
 *   <li><b>停机自唤醒</b>：若历史容器处于 {@code exited} 状态，自动 {@code startContainer} 唤醒，避免重复重建；</li>
 *   <li><b>资源与权限硬锁</b>：仅挂载会话专属 {@code /workspace}，强锁内存、CPU、PID 上限与 {@code CAP_DROP=ALL} / {@code no-new-privileges}；</li>
 *   <li><b>空闲回收保文件</b>：超时空闲自动销毁容器释放内存，宿主机工作区文件完整保留。</li>
 * </ol>
 */
@Component
public class DockerSandboxProvider implements SandboxProvider {

    private static final Logger log = LoggerFactory.getLogger(DockerSandboxProvider.class);

    public static final String LABEL_MANAGED = "harness.managed";
    public static final String LABEL_SESSION_ID = "harness.session-id";

    private final SandboxProperties properties;
    private final WorkspacePathGuard pathGuard;
    private final DockerClientFactory clientFactory;

    private volatile DockerClient dockerClient;
    private final Object clientInitLock = new Object();

    private final ConcurrentHashMap<String, SessionContainerState> activeSessions = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Object> sessionLocks = new ConcurrentHashMap<>();

    @Autowired
    public DockerSandboxProvider(
            SandboxProperties properties,
            WorkspacePathGuard pathGuard,
            DockerClientFactory clientFactory
    ) {
        this.properties = properties;
        this.pathGuard = pathGuard;
        this.clientFactory = clientFactory;
    }

    /** 测试专用构造函数：允许直接注入 Mock DockerClient 而不依赖本机 Docker Desktop */
    DockerSandboxProvider(
            SandboxProperties properties,
            WorkspacePathGuard pathGuard,
            DockerClient dockerClient
    ) {
        this.properties = properties;
        this.pathGuard = pathGuard;
        this.clientFactory = null;
        this.dockerClient = dockerClient;
    }

    @Override
    public String mode() {
        return "docker";
    }

    @Override
    public boolean isAvailable() {
        try {
            client().pingCmd().exec();
            return true;
        } catch (Exception ex) {
            return false;
        }
    }

    @Override
    public String availabilityDetail() {
        try {
            client().pingCmd().exec();
            return "Docker Daemon 连接正常（image=" + properties.getDocker().getImage()
                    + ", network=" + properties.getDocker().getNetworkMode() + "）";
        } catch (Exception ex) {
            return "Docker Daemon 不可用，请先启动 Docker Desktop 或检查 DOCKER_HOST 配置：" + rootMessage(ex);
        }
    }

    @Override
    public int activeContainerCount() {
        return activeSessions.size();
    }

    @Override
    public ExecuteResult execute(
            String sessionId,
            String command,
            String cwd,
            Duration timeout,
            Map<String, String> env
    ) {
        if (command == null || command.isBlank()) {
            return new ExecuteResult("命令不能为空", 1, false, false);
        }
        String containerCwd = pathGuard.resolveContainerCwd(sessionId, cwd);
        SessionContainerState state = ensureRunningContainer(sessionId);
        state.touch();

        Duration effectiveTimeout = (timeout != null && !timeout.isZero() && !timeout.isNegative())
                ? timeout
                : Duration.ofSeconds(properties.getCommandTimeoutSeconds());

        DockerClient docker = client();
        ExecCreateCmd createCmd = docker.execCreateCmd(state.containerId)
                .withAttachStdout(true)
                .withAttachStderr(true)
                .withWorkingDir(containerCwd)
                .withCmd("sh", "-lc", command);

        List<String> envList = buildEnvList(env);
        if (!envList.isEmpty()) {
            createCmd.withEnv(envList);
        }

        ExecCreateCmdResponse execResponse = createCmd.exec();
        String execId = execResponse.getId();

        BoundedFrameCollector collector = new BoundedFrameCollector(properties.getMaxOutputBytes());
        boolean completed;
        try {
            docker.execStartCmd(execId).exec(collector);
            completed = collector.awaitCompletion(effectiveTimeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            closeQuietly(collector);
            return new ExecuteResult("命令执行被中断", -1, false, true);
        }

        state.touch();
        String output = pathGuard.scrubHostPaths(sessionId, collector.outputText());
        if (!completed) {
            closeQuietly(collector);
            String timeoutNote = "\n[超时] 命令在 " + effectiveTimeout.toSeconds() + " 秒后被强制中断。";
            return new ExecuteResult(output + timeoutNote, -1, collector.isTruncated(), true);
        }

        if (collector.isTruncated()) {
            output = output + "\n... (输出已截断，超过上限 " + properties.getMaxOutputBytes() + " 字节)";
        }

        int exitCode = readExitCode(docker, execId);
        return new ExecuteResult(output, exitCode, collector.isTruncated(), false);
    }

    @Override
    public void dropSession(String sessionId) {
        Object lock = sessionLocks.computeIfAbsent(sessionId, k -> new Object());
        synchronized (lock) {
            SessionContainerState removed = activeSessions.remove(sessionId);
            String target = removed != null ? removed.containerId : WorkspacePathGuard.containerNameForSession(sessionId);
            removeContainerQuietly(target);
        }
    }

    @Override
    public int reapIdle(Duration idleThreshold) {
        if (idleThreshold == null || idleThreshold.isZero() || idleThreshold.isNegative()) {
            return 0;
        }
        Instant cutoff = Instant.now().minus(idleThreshold);
        int reaped = 0;
        for (Map.Entry<String, SessionContainerState> entry : activeSessions.entrySet()) {
            if (entry.getValue().lastActiveAt.isBefore(cutoff)) {
                log.info("[Sandbox] 回收空闲沙盒容器 session={} container={}",
                        entry.getKey(), entry.getValue().containerName);
                dropSession(entry.getKey());
                reaped++;
            }
        }
        return reaped;
    }

    @Override
    public void shutdown(boolean cleanupContainers) {
        if (cleanupContainers) {
            for (String sessionId : new ArrayList<>(activeSessions.keySet())) {
                dropSession(sessionId);
            }
        }
        DockerClient existing = this.dockerClient;
        if (existing != null) {
            try {
                existing.close();
            } catch (IOException ignored) {
                // ignore close errors during JVM shutdown
            }
        }
    }

    private SessionContainerState ensureRunningContainer(String sessionId) {
        SessionContainerState cached = activeSessions.get(sessionId);
        if (cached != null && isContainerRunning(cached.containerId)) {
            return cached;
        }

        Object lock = sessionLocks.computeIfAbsent(sessionId, k -> new Object());
        synchronized (lock) {
            SessionContainerState again = activeSessions.get(sessionId);
            if (again != null && isContainerRunning(again.containerId)) {
                return again;
            }

            DockerClient docker = client();
            Path hostWorkspace = pathGuard.ensureSessionWorkspace(sessionId);
            String containerName = WorkspacePathGuard.containerNameForSession(sessionId);

            // 1. 先检查同名历史容器是否存在（兼容停机唤醒或重启复用）
            try {
                InspectContainerResponse existing = docker.inspectContainerCmd(containerName).exec();
                String existingId = existing.getId();
                boolean running = existing.getState() != null && Boolean.TRUE.equals(existing.getState().getRunning());
                if (!running) {
                    log.info("[Sandbox] 唤醒已有沙盒容器 session={} container={}", sessionId, containerName);
                    docker.startContainerCmd(existingId).exec();
                }
                SessionContainerState recovered = new SessionContainerState(existingId, containerName);
                activeSessions.put(sessionId, recovered);
                return recovered;
            } catch (NotFoundException ignored) {
                // 容器不存在，进入新建流程
            } catch (Exception ex) {
                throw new IllegalStateException(
                        "Docker 沙盒容器检查失败（请确认 Docker Desktop 正在运行）：" + rootMessage(ex), ex
                );
            }

            // 2. 创建新的安全隔离容器（本地缺镜像时按配置自动拉取）
            String image = properties.getDocker().getImage();
            String containerId = createContainerWithOptionalPull(docker, image, sessionId, containerName, hostWorkspace);
            docker.startContainerCmd(containerId).exec();

            log.info("[Sandbox] 已创建并启动会话沙盒容器 session={} container={} id={} mount={}->/workspace network={}",
                    sessionId, containerName, containerId.substring(0, Math.min(12, containerId.length())),
                    hostWorkspace, properties.getDocker().getNetworkMode());

            SessionContainerState fresh = new SessionContainerState(containerId, containerName);
            activeSessions.put(sessionId, fresh);
            return fresh;
        }
    }

    private String createContainerWithOptionalPull(
            DockerClient docker,
            String image,
            String sessionId,
            String containerName,
            Path hostWorkspace
    ) {
        try {
            return createContainer(docker, image, sessionId, containerName, hostWorkspace);
        } catch (NotFoundException missingImage) {
            if (!properties.getDocker().isAutoPull()) {
                throw new IllegalStateException("本地不存在沙盒镜像 [" + image + "]，请先 docker pull 或构建镜像。", missingImage);
            }
            log.info("[Sandbox] 本地未找到镜像 [{}]，正在自动拉取...", image);
            try {
                boolean pulled = docker.pullImageCmd(image)
                        .exec(new ResultCallback.Adapter<PullResponseItem>() {})
                        .awaitCompletion(5, TimeUnit.MINUTES);
                if (!pulled) {
                    throw new IllegalStateException("拉取沙盒镜像超时: " + image);
                }
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("拉取沙盒镜像被中断: " + image, ex);
            }
            return createContainer(docker, image, sessionId, containerName, hostWorkspace);
        }
    }

    private String createContainer(
            DockerClient docker,
            String image,
            String sessionId,
            String containerName,
            Path hostWorkspace
    ) {
        SandboxProperties.Docker cfg = properties.getDocker();
        long memoryBytes = Math.max(128L, cfg.getMemoryLimitMb()) * 1024L * 1024L;
        long nanoCpus = Math.max(250_000_000L, Math.round(cfg.getCpuLimit() * 1_000_000_000L));
        long pidsLimit = Math.max(32L, cfg.getPidsLimit());
        String networkMode = (cfg.getNetworkMode() == null || cfg.getNetworkMode().isBlank())
                ? "bridge"
                : cfg.getNetworkMode().trim();

        HostConfig hostConfig = HostConfig.newHostConfig()
                .withBinds(new Bind(hostWorkspace.toString(), new Volume(WorkspacePathGuard.CONTAINER_WORKSPACE), AccessMode.rw))
                .withNetworkMode(networkMode)
                .withMemory(memoryBytes)
                .withNanoCPUs(nanoCpus)
                .withPidsLimit(pidsLimit)
                .withCapDrop(Capability.ALL)
                .withSecurityOpts(List.of("no-new-privileges:true"));

        Map<String, String> labels = new LinkedHashMap<>();
        labels.put(LABEL_MANAGED, "true");
        labels.put(LABEL_SESSION_ID, sessionId);

        CreateContainerResponse response = docker.createContainerCmd(image)
                .withName(containerName)
                .withWorkingDir(WorkspacePathGuard.CONTAINER_WORKSPACE)
                .withCmd("sh", "-c", "sleep infinity")
                .withLabels(labels)
                .withHostConfig(hostConfig)
                .exec();
        return response.getId();
    }

    private boolean isContainerRunning(String containerId) {
        try {
            InspectContainerResponse resp = client().inspectContainerCmd(containerId).exec();
            return resp.getState() != null && Boolean.TRUE.equals(resp.getState().getRunning());
        } catch (Exception ex) {
            return false;
        }
    }

    private void removeContainerQuietly(String containerIdOrName) {
        if (dockerClient == null) {
            return;
        }
        try {
            dockerClient.removeContainerCmd(containerIdOrName)
                    .withForce(true)
                    .withRemoveVolumes(true)
                    .exec();
        } catch (NotFoundException ignored) {
            // 已经不存在
        } catch (Exception ex) {
            log.warn("[Sandbox] 清理容器失败 container={} err={}", containerIdOrName, rootMessage(ex));
        }
    }

    private int readExitCode(DockerClient docker, String execId) {
        try {
            InspectExecResponse inspect = docker.inspectExecCmd(execId).exec();
            Long code = inspect.getExitCodeLong();
            return code != null ? code.intValue() : 0;
        } catch (Exception ex) {
            log.warn("[Sandbox] 读取 exec 退出码失败 execId={} err={}", execId, rootMessage(ex));
            return -1;
        }
    }

    private DockerClient client() {
        DockerClient current = this.dockerClient;
        if (current != null) {
            return current;
        }
        synchronized (clientInitLock) {
            if (this.dockerClient == null) {
                this.dockerClient = clientFactory.create(properties);
            }
            return this.dockerClient;
        }
    }

    private static List<String> buildEnvList(Map<String, String> env) {
        if (env == null || env.isEmpty()) {
            return List.of();
        }
        List<String> list = new ArrayList<>(env.size());
        for (Map.Entry<String, String> e : env.entrySet()) {
            if (e.getKey() != null && !e.getKey().isBlank() && e.getValue() != null) {
                list.add(e.getKey().trim() + "=" + e.getValue());
            }
        }
        return list;
    }

    private static void closeQuietly(ResultCallback.Adapter<Frame> callback) {
        try {
            callback.close();
        } catch (IOException ignored) {
            // ignore
        }
    }

    private static String rootMessage(Throwable ex) {
        Throwable cur = ex;
        while (cur.getCause() != null) {
            cur = cur.getCause();
        }
        return cur.getMessage() != null ? cur.getMessage() : cur.getClass().getSimpleName();
    }

    private static final class SessionContainerState {
        final String containerId;
        final String containerName;
        volatile Instant lastActiveAt;

        SessionContainerState(String containerId, String containerName) {
            this.containerId = containerId;
            this.containerName = containerName;
            this.lastActiveAt = Instant.now();
        }

        void touch() {
            this.lastActiveAt = Instant.now();
        }
    }

    /** 有界流式帧收集器：防止海量 stdout/stderr 撑爆内存或 LLM 上下文 */
    static final class BoundedFrameCollector extends ResultCallback.Adapter<Frame> {
        private final int maxBytes;
        private final ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        private final AtomicBoolean truncated = new AtomicBoolean(false);

        BoundedFrameCollector(int maxBytes) {
            this.maxBytes = Math.max(1024, maxBytes);
        }

        @Override
        public synchronized void onNext(Frame frame) {
            if (frame == null || frame.getPayload() == null) {
                return;
            }
            byte[] payload = frame.getPayload();
            int remaining = maxBytes - buffer.size();
            if (remaining <= 0) {
                truncated.set(true);
                return;
            }
            if (payload.length > remaining) {
                buffer.write(payload, 0, remaining);
                truncated.set(true);
            } else {
                buffer.write(payload, 0, payload.length);
            }
        }

        synchronized String outputText() {
            return buffer.toString(StandardCharsets.UTF_8);
        }

        boolean isTruncated() {
            return truncated.get();
        }
    }
}
