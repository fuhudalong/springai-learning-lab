package com.harness.sandbox.workspace;

import com.harness.sandbox.config.SandboxProperties;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.stream.Stream;

/**
 * 会话工作区路径守卫（对标 ba/host/paths.py + _docker_mount_validation.py）。
 *
 * <h3>核心职责</h3>
 * <ol>
 *   <li><b>会话严格目录隔离</b>：为每个会话分配专属宿主机目录 {@code <workspaceRoot>/<safeSessionId>/workspace}；</li>
 *   <li><b>防目录穿越与符号链接逃逸</b>：同时校验 {@code normalize()} 与已存在祖先目录的 {@code toRealPath()}；</li>
 *   <li><b>沙盒路径双向映射与脱敏</b>：统一将模型视角路径（相对路径或 {@code /workspace/...}）映射至宿主机目录，
 *       并在回传给模型前把所有宿主机绝对路径彻底脱敏为 {@code /workspace}。</li>
 * </ol>
 */
@Component
public class WorkspacePathGuard {

    public static final String CONTAINER_WORKSPACE = "/workspace";

    private final Path baseRoot;

    @Autowired
    public WorkspacePathGuard(SandboxProperties properties) {
        this(Path.of(properties.getWorkspaceRoot()));
    }

    public WorkspacePathGuard(Path baseRoot) {
        this.baseRoot = baseRoot.toAbsolutePath().normalize();
    }

    public Path baseRoot() {
        return baseRoot;
    }

    /** 确保指定会话的宿主机 workspace 目录存在并返回规范绝对路径 */
    public Path ensureSessionWorkspace(String sessionId) {
        Path ws = sessionWorkspaceRoot(sessionId);
        try {
            Files.createDirectories(ws);
            return ws.toRealPath();
        } catch (IOException ex) {
            throw new UncheckedIOException("无法创建会话工作区目录: " + ws, ex);
        }
    }

    /** 计算指定会话对应的宿主机根目录（不自动建目录，供只读状态查询使用） */
    public Path sessionWorkspaceRoot(String sessionId) {
        String key = sanitizeSessionKey(sessionId);
        return baseRoot.resolve(key).resolve("workspace").normalize();
    }

    /** 删除指定会话的整个宿主机目录（删除会话时联动调用） */
    public void deleteSessionDirectory(String sessionId) {
        Path sessionDir = baseRoot.resolve(sanitizeSessionKey(sessionId)).normalize();
        if (!sessionDir.startsWith(baseRoot) || !Files.exists(sessionDir)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(sessionDir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException ignored) {
                    // 忽略个别文件锁，避免阻塞会话删除
                }
            });
        } catch (IOException ignored) {
            // best-effort cleanup
        }
    }

    /**
     * 将模型传入的相对路径或 {@code /workspace/...} 路径解析为严格受限的宿主机 {@link Path}。
     */
    public Path resolveHostPath(String sessionId, String rawPath) {
        Path workspaceRoot = ensureSessionWorkspace(sessionId);
        String relative = normalizeToRelativePosix(rawPath);
        Path candidate = relative.isEmpty()
                ? workspaceRoot
                : workspaceRoot.resolve(relative).normalize();

        if (!candidate.startsWith(workspaceRoot)) {
            throw new SecurityException("非法路径越界：只允许访问当前会话工作区 /workspace 内的文件，收到: " + rawPath);
        }

        // 防符号链接逃逸：校验路径本身或最近已存在的父目录 realPath 仍在工作区内
        verifyNoSymlinkEscape(workspaceRoot, candidate, rawPath);
        return candidate;
    }

    /**
     * 将用户/模型传入的 cwd 转换为容器内合法工作路径（如 {@code /workspace} 或 {@code /workspace/src}）。
     */
    public String resolveContainerCwd(String sessionId, String rawCwd) {
        Path workspaceRoot = ensureSessionWorkspace(sessionId);
        Path hostDir = resolveHostPath(sessionId, (rawCwd == null || rawCwd.isBlank()) ? "." : rawCwd);
        return toContainerPath(workspaceRoot, hostDir);
    }

    /** 把宿主机路径转为模型可见的展示路径（相对路径，根目录为 "."） */
    public String toDisplayRelativePath(Path workspaceRoot, Path target) {
        Path rel = workspaceRoot.relativize(target.toAbsolutePath().normalize());
        String posix = rel.toString().replace('\\', '/');
        return posix.isEmpty() ? "." : posix;
    }

    /** 把宿主机路径转为容器内绝对路径（/workspace 或 /workspace/...） */
    public String toContainerPath(Path workspaceRoot, Path target) {
        String rel = toDisplayRelativePath(workspaceRoot, target);
        return ".".equals(rel) ? CONTAINER_WORKSPACE : CONTAINER_WORKSPACE + "/" + rel;
    }

    /** 清理输出文本中可能暴露的宿主机绝对路径，统一替换为 /workspace */
    public String scrubHostPaths(String sessionId, String text) {
        if (text == null || text.isEmpty()) {
            return "";
        }
        Path ws = sessionWorkspaceRoot(sessionId);
        String nativePath = ws.toString();
        String posixPath = nativePath.replace('\\', '/');
        String scrubbed = text.replace(nativePath, CONTAINER_WORKSPACE)
                .replace(posixPath, CONTAINER_WORKSPACE);

        // 也清理 baseRoot 自身，防止报错栈暴露宿主机用户名目录
        String baseNative = baseRoot.toString();
        String basePosix = baseNative.replace('\\', '/');
        return scrubbed.replace(baseNative, "<workspaces>")
                .replace(basePosix, "<workspaces>");
    }

    /** 为容器命名与目录隔离生成确定性、纯 ASCII 的会话标识 */
    public static String sanitizeSessionKey(String sessionId) {
        String safe = (sessionId == null || sessionId.isBlank()) ? "default-session" : sessionId.trim();
        String cleaned = safe.replaceAll("[^a-zA-Z0-9._-]", "_");
        if (cleaned.length() > 36) {
            cleaned = cleaned.substring(0, 36);
        }
        // 追加短哈希确保任意含特殊字符或超长 sessionId 都不发生碰撞
        return cleaned + "-" + shortHash(safe);
    }

    /** 生成合规的 Docker 容器名（仅小写字母/数字/连字符） */
    public static String containerNameForSession(String sessionId) {
        String safe = (sessionId == null || sessionId.isBlank()) ? "default-session" : sessionId.trim();
        return "harness-sb-" + shortHash(safe);
    }

    private static String normalizeToRelativePosix(String rawPath) {
        if (rawPath == null || rawPath.isBlank() || ".".equals(rawPath.trim()) || "./".equals(rawPath.trim())) {
            return "";
        }
        String p = rawPath.trim().replace('\\', '/');

        // 拒绝 Windows 盘符绝对路径（如 C:/Windows/...）
        if (p.length() >= 2 && Character.isLetter(p.charAt(0)) && p.charAt(1) == ':') {
            throw new SecurityException("禁止使用宿主机盘符路径，请使用 /workspace 相对路径: " + rawPath);
        }

        if (p.equals(CONTAINER_WORKSPACE) || p.equals(CONTAINER_WORKSPACE + "/")) {
            return "";
        }
        if (p.startsWith(CONTAINER_WORKSPACE + "/")) {
            return p.substring(CONTAINER_WORKSPACE.length() + 1);
        }
        if (p.startsWith("/")) {
            throw new SecurityException("禁止访问工作区之外的绝对路径，请使用 /workspace 内路径: " + rawPath);
        }
        return p;
    }

    private static void verifyNoSymlinkEscape(Path workspaceRoot, Path candidate, String rawPath) {
        Path probe = candidate;
        while (probe != null && !Files.exists(probe)) {
            probe = probe.getParent();
        }
        if (probe == null) {
            throw new SecurityException("非法路径: " + rawPath);
        }
        try {
            Path realProbe = probe.toRealPath();
            if (!realProbe.startsWith(workspaceRoot)) {
                throw new SecurityException("检测到符号链接逃逸工作区，已拦截: " + rawPath);
            }
        } catch (IOException ex) {
            throw new SecurityException("路径校验失败: " + rawPath, ex);
        }
    }

    private static String shortHash(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(input.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest, 0, 6);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 不可用", ex);
        }
    }
}
