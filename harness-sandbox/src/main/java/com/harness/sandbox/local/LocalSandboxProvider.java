package com.harness.sandbox.local;

import com.harness.core.model.sandbox.ExecuteResult;
import com.harness.sandbox.config.SandboxProperties;
import com.harness.sandbox.provider.SandboxProvider;
import com.harness.sandbox.workspace.WorkspacePathGuard;
import org.springframework.stereotype.Component;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * 显式本地受限子进程执行器（仅当配置 {@code harness.sandbox.mode=local} 时启用，绝不在 Docker 不可用时静默降级）。
 */
@Component
public class LocalSandboxProvider implements SandboxProvider {

    private final SandboxProperties properties;
    private final WorkspacePathGuard pathGuard;

    public LocalSandboxProvider(SandboxProperties properties, WorkspacePathGuard pathGuard) {
        this.properties = properties;
        this.pathGuard = pathGuard;
    }

    @Override
    public String mode() {
        return "local";
    }

    @Override
    public boolean isAvailable() {
        return true;
    }

    @Override
    public String availabilityDetail() {
        return "Local 开发模式已启用（无容器隔离，仅建议在本机无 Docker Desktop 时调试使用）";
    }

    @Override
    public int activeContainerCount() {
        return 0;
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
        Path hostCwd = pathGuard.resolveHostPath(sessionId, (cwd == null || cwd.isBlank()) ? "." : cwd);
        Duration effectiveTimeout = (timeout != null && !timeout.isZero() && !timeout.isNegative())
                ? timeout
                : Duration.ofSeconds(properties.getCommandTimeoutSeconds());

        boolean isWindows = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
        List<String> cmd = isWindows
                ? List.of("powershell.exe", "-NoProfile", "-Command", command)
                : List.of("sh", "-lc", command);

        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.directory(hostCwd.toFile());
        pb.redirectErrorStream(true);
        if (env != null && !env.isEmpty()) {
            pb.environment().putAll(env);
        }

        try {
            Process proc = pb.start();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            int maxBytes = Math.max(1024, properties.getMaxOutputBytes());
            boolean[] truncated = {false};

            Thread reader = Thread.ofVirtual().start(() -> {
                try (InputStream is = proc.getInputStream()) {
                    byte[] buf = new byte[4096];
                    int read;
                    while ((read = is.read(buf)) != -1) {
                        int remaining = maxBytes - out.size();
                        if (remaining <= 0) {
                            truncated[0] = true;
                            continue;
                        }
                        if (read > remaining) {
                            out.write(buf, 0, remaining);
                            truncated[0] = true;
                        } else {
                            out.write(buf, 0, read);
                        }
                    }
                } catch (IOException ignored) {
                    // process closed stream
                }
            });

            boolean finished = proc.waitFor(effectiveTimeout.toMillis(), TimeUnit.MILLISECONDS);
            if (!finished) {
                proc.destroyForcibly();
                reader.join(500);
                String text = pathGuard.scrubHostPaths(sessionId, out.toString(StandardCharsets.UTF_8));
                return new ExecuteResult(text + "\n[超时] 命令在 " + effectiveTimeout.toSeconds() + " 秒后被终止。", -1, truncated[0], true);
            }
            reader.join(1000);
            String text = pathGuard.scrubHostPaths(sessionId, out.toString(StandardCharsets.UTF_8));
            if (truncated[0]) {
                text = text + "\n... (输出已截断，超过上限 " + maxBytes + " 字节)";
            }
            return new ExecuteResult(text, proc.exitValue(), truncated[0], false);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return new ExecuteResult("命令执行被中断", -1, false, true);
        } catch (IOException ex) {
            return new ExecuteResult("本地命令启动失败: " + ex.getMessage(), -1, false, false);
        }
    }

    @Override
    public void dropSession(String sessionId) {
        // local 模式无常驻容器
    }

    @Override
    public int reapIdle(Duration idleThreshold) {
        return 0;
    }

    @Override
    public void shutdown(boolean cleanupContainers) {
        // no-op
    }
}
