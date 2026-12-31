package com.harness.sandbox.workspace;

import com.harness.core.model.sandbox.EditResult;
import com.harness.core.model.sandbox.GrepMatch;
import com.harness.core.model.sandbox.LsEntry;
import com.harness.core.model.sandbox.ReadResult;
import com.harness.core.model.sandbox.WriteResult;
import com.harness.core.spi.FileSystem;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.MalformedInputException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.PathMatcher;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;
import java.util.stream.Stream;

/**
 * 基于绑定挂载目录的会话工作区文件系统（对标 ba/host/tool_host/file_ops.py）。
 *
 * <p>文件读写直接操作宿主机上的会话挂载目录（毫秒级延迟，免起容器 exec，写入后容器内 {@code /workspace} 立即可见），
 * 所有路径一律先经 {@link WorkspacePathGuard} 严格防逃逸校验。</p>
 */
@Component
public class LocalWorkspaceFileSystem implements FileSystem {

    public static final int DEFAULT_READ_LIMIT = 200;
    public static final int MAX_READ_LIMIT = 1000;
    public static final int MAX_LINE_CHARS = 2000;
    public static final int DEFAULT_MAX_GREP_MATCHES = 50;
    private static final long MAX_TEXT_FILE_BYTES = 5L * 1024 * 1024; // 5MB

    /** 禁止使用纯文本 Write 伪造的二进制办公文档后缀（对标 ba/host/tool_host/prompt_contribution.py） */
    private static final Set<String> FORBIDDEN_TEXT_WRITE_EXTENSIONS = Set.of(
            ".docx", ".doc", ".xlsx", ".xls", ".pptx", ".ppt", ".pdf", ".zip", ".png", ".jpg", ".jpeg", ".gif"
    );

    private final WorkspacePathGuard pathGuard;

    public LocalWorkspaceFileSystem(WorkspacePathGuard pathGuard) {
        this.pathGuard = pathGuard;
    }

    @Override
    public ReadResult readFile(String sessionId, String path, int offset, int limit) {
        Path wsRoot = pathGuard.ensureSessionWorkspace(sessionId);
        Path file = pathGuard.resolveHostPath(sessionId, path);
        String displayPath = pathGuard.toDisplayRelativePath(wsRoot, file);

        if (!Files.exists(file)) {
            throw new IllegalArgumentException("文件不存在: " + displayPath);
        }
        if (Files.isDirectory(file)) {
            throw new IllegalArgumentException("目标是目录而非文件，请改用 ListDir: " + displayPath);
        }

        try {
            long size = Files.size(file);
            if (size > MAX_TEXT_FILE_BYTES) {
                throw new IllegalArgumentException(
                        "文件体积过大（" + size + " 字节），请改用 Bash 配合 head/tail/rg/python 分段处理: " + displayPath
                );
            }
            List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
            int totalLines = lines.size();
            int safeOffset = Math.max(0, offset);
            int safeLimit = limit <= 0 ? DEFAULT_READ_LIMIT : Math.min(limit, MAX_READ_LIMIT);

            if (totalLines == 0 || safeOffset >= totalLines) {
                return new ReadResult(displayPath, "", safeOffset + 1, safeOffset, totalLines, false);
            }

            int endExclusive = Math.min(totalLines, safeOffset + safeLimit);
            StringBuilder sb = new StringBuilder();
            for (int i = safeOffset; i < endExclusive; i++) {
                String line = lines.get(i);
                if (line.length() > MAX_LINE_CHARS) {
                    line = line.substring(0, MAX_LINE_CHARS) + "... (line truncated)";
                }
                if (i > safeOffset) {
                    sb.append('\n');
                }
                sb.append(String.format(Locale.ROOT, "%6d\t%s", i + 1, line));
            }
            boolean truncated = endExclusive < totalLines;
            return new ReadResult(displayPath, sb.toString(), safeOffset + 1, endExclusive, totalLines, truncated);
        } catch (MalformedInputException ex) {
            throw new IllegalArgumentException("该文件为二进制文件或非 UTF-8 编码，无法直接作为纯文本读取: " + displayPath);
        } catch (IOException ex) {
            throw new UncheckedIOException("读取文件失败: " + displayPath, ex);
        }
    }

    @Override
    public WriteResult writeFile(String sessionId, String path, String content) {
        Path wsRoot = pathGuard.ensureSessionWorkspace(sessionId);
        Path file = pathGuard.resolveHostPath(sessionId, path);
        String displayPath = pathGuard.toDisplayRelativePath(wsRoot, file);

        String lowerName = file.getFileName().toString().toLowerCase(Locale.ROOT);
        for (String ext : FORBIDDEN_TEXT_WRITE_EXTENSIONS) {
            if (lowerName.endsWith(ext)) {
                throw new IllegalArgumentException(
                        "Write 工具仅支持纯文本文件，禁止用纯文本伪造二进制格式 (" + ext + ")。"
                                + "如需生成该类文件，请在 Bash 中使用 Python 库（如 openpyxl/python-docx/matplotlib）生成。"
                );
            }
        }

        byte[] bytes = (content != null ? content : "").getBytes(StandardCharsets.UTF_8);
        return writeBytesInternal(wsRoot, file, displayPath, bytes);
    }

    @Override
    public WriteResult writeBytes(String sessionId, String path, byte[] bytes) {
        Path wsRoot = pathGuard.ensureSessionWorkspace(sessionId);
        Path file = pathGuard.resolveHostPath(sessionId, path);
        String displayPath = pathGuard.toDisplayRelativePath(wsRoot, file);
        return writeBytesInternal(wsRoot, file, displayPath, bytes != null ? bytes : new byte[0]);
    }

    @Override
    public EditResult editFile(String sessionId, String path, String oldText, String newText) {
        if (oldText == null || oldText.isEmpty()) {
            throw new IllegalArgumentException("oldText 不能为空");
        }
        Path wsRoot = pathGuard.ensureSessionWorkspace(sessionId);
        Path file = pathGuard.resolveHostPath(sessionId, path);
        String displayPath = pathGuard.toDisplayRelativePath(wsRoot, file);

        if (!Files.exists(file) || Files.isDirectory(file)) {
            throw new IllegalArgumentException("目标文件不存在: " + displayPath);
        }

        try {
            String original = Files.readString(file, StandardCharsets.UTF_8);
            int firstIdx = original.indexOf(oldText);
            if (firstIdx < 0) {
                throw new IllegalArgumentException(
                        "在 " + displayPath + " 中未找到完全匹配的 oldText，请先用 Read 核对精确文本与缩进后重试。"
                );
            }
            int secondIdx = original.indexOf(oldText, firstIdx + oldText.length());
            if (secondIdx >= 0) {
                throw new IllegalArgumentException(
                        "在 " + displayPath + " 中找到多处相同的 oldText，请补充更多前后上下文行使其唯一匹配。"
                );
            }
            String replacement = newText != null ? newText : "";
            String updated = original.substring(0, firstIdx) + replacement + original.substring(firstIdx + oldText.length());
            Files.writeString(file, updated, StandardCharsets.UTF_8);
            return new EditResult(displayPath, 1);
        } catch (IOException ex) {
            throw new UncheckedIOException("编辑文件失败: " + displayPath, ex);
        }
    }

    @Override
    public List<LsEntry> listDirectory(String sessionId, String path) {
        Path wsRoot = pathGuard.ensureSessionWorkspace(sessionId);
        Path dir = pathGuard.resolveHostPath(sessionId, path);
        String displayPath = pathGuard.toDisplayRelativePath(wsRoot, dir);

        if (!Files.exists(dir)) {
            throw new IllegalArgumentException("目录不存在: " + displayPath);
        }
        if (!Files.isDirectory(dir)) {
            throw new IllegalArgumentException("目标不是目录: " + displayPath);
        }

        try (Stream<Path> children = Files.list(dir)) {
            return children
                    .map(p -> {
                        boolean isDir = Files.isDirectory(p);
                        long size = 0L;
                        if (!isDir) {
                            try {
                                size = Files.size(p);
                            } catch (IOException ignored) {
                                size = 0L;
                            }
                        }
                        return new LsEntry(p.getFileName().toString(), isDir, size);
                    })
                    .sorted(Comparator.comparing(LsEntry::directory).reversed()
                            .thenComparing(LsEntry::name, String.CASE_INSENSITIVE_ORDER))
                    .toList();
        } catch (IOException ex) {
            throw new UncheckedIOException("列出目录失败: " + displayPath, ex);
        }
    }

    @Override
    public List<GrepMatch> grep(String sessionId, String pattern, String path, String includeGlob, int maxMatches) {
        if (pattern == null || pattern.isBlank()) {
            throw new IllegalArgumentException("搜索表达式 pattern 不能为空");
        }
        Pattern compiled;
        try {
            compiled = Pattern.compile(pattern);
        } catch (PatternSyntaxException ex) {
            throw new IllegalArgumentException("正则表达式语法无效: " + ex.getDescription());
        }

        int safeMax = maxMatches <= 0 ? DEFAULT_MAX_GREP_MATCHES : Math.min(maxMatches, 200);
        Path wsRoot = pathGuard.ensureSessionWorkspace(sessionId);
        Path start = pathGuard.resolveHostPath(sessionId, path);
        if (!Files.exists(start)) {
            throw new IllegalArgumentException("搜索路径不存在: " + pathGuard.toDisplayRelativePath(wsRoot, start));
        }

        PathMatcher globMatcher = (includeGlob != null && !includeGlob.isBlank())
                ? FileSystems.getDefault().getPathMatcher("glob:" + includeGlob.trim())
                : null;

        List<GrepMatch> matches = new ArrayList<>();
        try (Stream<Path> walk = Files.walk(start, 8)) {
            List<Path> files = walk
                    .filter(Files::isRegularFile)
                    .filter(p -> !isIgnoredPath(wsRoot, p))
                    .sorted()
                    .toList();

            for (Path file : files) {
                if (matches.size() >= safeMax) {
                    break;
                }
                if (globMatcher != null && !globMatcher.matches(file.getFileName())) {
                    continue;
                }
                long size = Files.size(file);
                if (size > MAX_TEXT_FILE_BYTES) {
                    continue;
                }
                List<String> lines;
                try {
                    lines = Files.readAllLines(file, StandardCharsets.UTF_8);
                } catch (IOException ignored) {
                    // 跳过二进制文件或非 UTF-8 文件
                    continue;
                }
                String displayPath = pathGuard.toDisplayRelativePath(wsRoot, file);
                for (int i = 0; i < lines.size(); i++) {
                    String line = lines.get(i);
                    if (compiled.matcher(line).find()) {
                        String snippet = line.length() > 300 ? line.substring(0, 300) + "..." : line;
                        matches.add(new GrepMatch(displayPath, i + 1, snippet));
                        if (matches.size() >= safeMax) {
                            break;
                        }
                    }
                }
            }
            return List.copyOf(matches);
        } catch (IOException ex) {
            throw new UncheckedIOException("工作区搜索失败", ex);
        }
    }

    private WriteResult writeBytesInternal(Path wsRoot, Path file, String displayPath, byte[] bytes) {
        try {
            if (file.equals(wsRoot) || Files.isDirectory(file)) {
                throw new IllegalArgumentException("目标路径是目录，无法写入文件: " + displayPath);
            }
            Path parent = file.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Files.write(file, bytes);
            return new WriteResult(displayPath, bytes.length);
        } catch (IOException ex) {
            throw new UncheckedIOException("写入文件失败: " + displayPath, ex);
        }
    }

    private static boolean isIgnoredPath(Path wsRoot, Path file) {
        Path rel = wsRoot.relativize(file);
        for (Path part : rel) {
            String name = part.toString();
            if (".git".equals(name) || "node_modules".equals(name) || "__pycache__".equals(name) || ".venv".equals(name)) {
                return true;
            }
        }
        return false;
    }
}
