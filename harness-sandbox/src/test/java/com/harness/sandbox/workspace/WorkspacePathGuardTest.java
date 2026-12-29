package com.harness.sandbox.workspace;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 验证会话工作区路径隔离、目录穿越拦截、/workspace 双向映射与宿主机路径脱敏。
 */
class WorkspacePathGuardTest {

    @TempDir
    Path tempDir;

    @Test
    void isolatesSessionsIntoSeparateDirectories() {
        WorkspacePathGuard guard = new WorkspacePathGuard(tempDir);
        Path wsA = guard.ensureSessionWorkspace("session-a");
        Path wsB = guard.ensureSessionWorkspace("session-b");

        assertNotEquals(wsA, wsB);
        assertTrue(wsA.startsWith(tempDir));
        assertTrue(wsB.startsWith(tempDir));
    }

    @Test
    void mapsRelativeAndContainerWorkspacePaths() {
        WorkspacePathGuard guard = new WorkspacePathGuard(tempDir);
        Path ws = guard.ensureSessionWorkspace("s1");

        Path p1 = guard.resolveHostPath("s1", "src/app.py");
        Path p2 = guard.resolveHostPath("s1", "/workspace/src/app.py");
        assertEquals(p1, p2);
        assertEquals("src/app.py", guard.toDisplayRelativePath(ws, p1));
        assertEquals("/workspace/src/app.py", guard.toContainerPath(ws, p1));
        assertEquals("/workspace", guard.resolveContainerCwd("s1", "."));
        assertEquals("/workspace/scripts", guard.resolveContainerCwd("s1", "scripts"));
    }

    @Test
    void blocksTraversalAndHostAbsolutePaths() {
        WorkspacePathGuard guard = new WorkspacePathGuard(tempDir);
        guard.ensureSessionWorkspace("s1");

        assertThrows(SecurityException.class, () -> guard.resolveHostPath("s1", "../../etc/passwd"));
        assertThrows(SecurityException.class, () -> guard.resolveHostPath("s1", "/etc/passwd"));
        assertThrows(SecurityException.class, () -> guard.resolveHostPath("s1", "C:/Windows/System32"));
        assertThrows(SecurityException.class, () -> guard.resolveHostPath("s1", "/workspace/../../secret.txt"));
    }

    @Test
    void scrubsHostAbsolutePathsFromOutput() {
        WorkspacePathGuard guard = new WorkspacePathGuard(tempDir);
        Path ws = guard.ensureSessionWorkspace("s1");
        String leaked = "Traceback: File \"" + ws.resolve("main.py") + "\", line 3";

        String scrubbed = guard.scrubHostPaths("s1", leaked);
        assertFalse(scrubbed.contains(tempDir.toString()));
        assertTrue(scrubbed.contains("/workspace"));
    }

    @Test
    void containerNameIsDeterministicAndDockerCompliant() {
        String c1 = WorkspacePathGuard.containerNameForSession("会话/特殊字符?123");
        String c2 = WorkspacePathGuard.containerNameForSession("会话/特殊字符?123");
        String c3 = WorkspacePathGuard.containerNameForSession("other-session");

        assertEquals(c1, c2);
        assertNotEquals(c1, c3);
        assertTrue(c1.matches("^harness-sb-[0-9a-f]{12}$"));
    }
}
