package com.harness.server.controller;

import com.harness.core.model.sandbox.LsEntry;
import com.harness.core.model.sandbox.ReadResult;
import com.harness.core.model.sandbox.SandboxStatus;
import com.harness.core.model.sandbox.WriteResult;
import com.harness.core.spi.ExecutionRuntime;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.util.List;
import java.util.Map;

/**
 * 沙盒状态与会话工作区文件接口（只依赖 {@link ExecutionRuntime} SPI，供前端工作区面板与文件上传调用）。
 */
@RestController
@RequestMapping("/api")
public class WorkspaceController {

    private static final long MAX_UPLOAD_BYTES = 10L * 1024 * 1024; // 10MB

    private final ExecutionRuntime executionRuntime;

    public WorkspaceController(ExecutionRuntime executionRuntime) {
        this.executionRuntime = executionRuntime;
    }

    /** 查询当前沙盒模式（docker / local）、Docker Daemon 连通状态、活跃容器数与配置摘要 */
    @GetMapping("/sandbox/status")
    public SandboxStatus sandboxStatus() {
        return executionRuntime.status();
    }

    /** 列出指定会话工作区指定目录的文件与子目录 */
    @GetMapping("/sessions/{sessionId}/workspace/files")
    public ResponseEntity<?> listFiles(
            @PathVariable String sessionId,
            @RequestParam(defaultValue = ".") String path
    ) {
        try {
            List<LsEntry> entries = executionRuntime.listDirectory(sessionId, path);
            return ResponseEntity.ok(Map.of(
                    "sessionId", sessionId,
                    "path", path,
                    "workspaceRoot", executionRuntime.containerWorkspacePath(),
                    "entries", entries
            ));
        } catch (SecurityException ex) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Map.of("error", ex.getMessage()));
        } catch (IllegalArgumentException ex) {
            return ResponseEntity.badRequest().body(Map.of("error", ex.getMessage()));
        }
    }

    /** 分页读取会话工作区文本文件供前端预览 */
    @GetMapping("/sessions/{sessionId}/workspace/file")
    public ResponseEntity<?> readFile(
            @PathVariable String sessionId,
            @RequestParam String path,
            @RequestParam(defaultValue = "0") int offset,
            @RequestParam(defaultValue = "400") int limit
    ) {
        try {
            ReadResult result = executionRuntime.readFile(sessionId, path, offset, limit);
            return ResponseEntity.ok(result);
        } catch (SecurityException ex) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Map.of("error", ex.getMessage()));
        } catch (IllegalArgumentException ex) {
            return ResponseEntity.badRequest().body(Map.of("error", ex.getMessage()));
        }
    }

    /** 上传文件到指定会话的隔离工作区（上传后容器内 /workspace 立即可见） */
    @PostMapping(value = "/sessions/{sessionId}/workspace/upload", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<?> uploadFile(
            @PathVariable String sessionId,
            @RequestParam("file") MultipartFile file,
            @RequestParam(value = "dir", defaultValue = "") String dir
    ) {
        if (file == null || file.isEmpty()) {
            return ResponseEntity.badRequest().body(Map.of("error", "上传文件不能为空"));
        }
        if (file.getSize() > MAX_UPLOAD_BYTES) {
            return ResponseEntity.badRequest().body(Map.of("error", "单文件不能超过 10MB"));
        }
        String originalName = file.getOriginalFilename();
        String safeName = sanitizeFilename(originalName);
        if (safeName.isEmpty()) {
            return ResponseEntity.badRequest().body(Map.of("error", "文件名无效"));
        }
        String cleanDir = (dir == null || dir.isBlank() || ".".equals(dir.trim()))
                ? ""
                : dir.trim().replace('\\', '/').replaceAll("^/+|/+$", "");
        String targetPath = cleanDir.isEmpty() ? safeName : cleanDir + "/" + safeName;

        try {
            WriteResult written = executionRuntime.writeBytes(sessionId, targetPath, file.getBytes());
            return ResponseEntity.ok(written);
        } catch (SecurityException ex) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Map.of("error", ex.getMessage()));
        } catch (IllegalArgumentException | IOException ex) {
            return ResponseEntity.badRequest().body(Map.of("error", ex.getMessage()));
        }
    }

    /** 手动重置/销毁指定会话的沙盒容器（默认保留工作区文件，传 deleteFiles=true 时连同目录删除） */
    @DeleteMapping("/sessions/{sessionId}/sandbox")
    public ResponseEntity<?> resetSessionSandbox(
            @PathVariable String sessionId,
            @RequestParam(defaultValue = "false") boolean deleteFiles
    ) {
        executionRuntime.dropSession(sessionId, deleteFiles);
        return ResponseEntity.ok(Map.of(
                "sessionId", sessionId,
                "containerDropped", true,
                "filesDeleted", deleteFiles
        ));
    }

    private static String sanitizeFilename(String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        String normalized = raw.replace('\\', '/');
        int slash = normalized.lastIndexOf('/');
        String base = slash >= 0 ? normalized.substring(slash + 1) : normalized;
        base = base.trim();
        if (base.isEmpty() || ".".equals(base) || "..".equals(base)) {
            return "";
        }
        return base;
    }
}
