package com.harness.tools.sandbox;

import com.harness.core.model.sandbox.EditResult;
import com.harness.core.model.sandbox.ExecuteResult;
import com.harness.core.model.sandbox.GrepMatch;
import com.harness.core.model.sandbox.LsEntry;
import com.harness.core.model.sandbox.ReadResult;
import com.harness.core.model.sandbox.SandboxStatus;
import com.harness.core.model.tool.ToolCallContext;
import com.harness.core.model.tool.ToolResult;
import com.harness.core.model.sandbox.WriteResult;
import com.harness.core.spi.ExecutionRuntime;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 验证 BashToolProvider 与 FileOpsToolProvider 对 ExecutionRuntime SPI 的调用与参数校验。
 */
class SandboxToolProvidersTest {

    private static final ToolCallContext CTX = new ToolCallContext("sess-test", "run-1", "main", "tc-1", 1, null, Map.of());

    @Test
    void bashRequiresDescriptionAndPropagatesSessionAndExitCode() {
        StubExecutionRuntime rt = new StubExecutionRuntime();
        BashToolProvider bash = new BashToolProvider(rt);

        ToolResult missingDesc = bash.callTool("Bash", Map.of("command", "ls"), CTX);
        assertTrue(missingDesc.isError());
        assertTrue(missingDesc.output().contains("description"));

        ToolResult ok = bash.callTool("Bash", Map.of("command", "python -V", "description", "查看 Python 版本"), CTX);
        assertFalse(ok.isError());
        assertEquals("sess-test", rt.lastSessionId);
        assertEquals("python -V", rt.lastCommand);
        assertTrue(ok.output().contains("Python 3.12"));

        rt.nextExecuteResult = new ExecuteResult("syntax error", 2, false, false);
        ToolResult failed = bash.callTool("Bash", Map.of("command", "bad", "description", "触发错误"), CTX);
        assertTrue(failed.isError());
        assertTrue(failed.output().contains("exitCode=2"));
    }

    @Test
    void fileOpsSupportsAllFiveTools() {
        StubExecutionRuntime rt = new StubExecutionRuntime();
        FileOpsToolProvider fileOps = new FileOpsToolProvider(rt);
        assertEquals(5, fileOps.listTools().size());

        ToolResult w = fileOps.callTool("Write", Map.of("path", "a.py", "content", "print(1)"), CTX);
        assertFalse(w.isError());
        assertTrue(w.output().contains("a.py"));

        ToolResult r = fileOps.callTool("Read", Map.of("path", "a.py"), CTX);
        assertFalse(r.isError());
        assertTrue(r.output().contains("1\tprint(1)"));

        ToolResult e = fileOps.callTool("Edit", Map.of("path", "a.py", "oldText", "1", "newText", "2"), CTX);
        assertFalse(e.isError());

        ToolResult ls = fileOps.callTool("ListDir", Map.of(), CTX);
        assertFalse(ls.isError());
        assertTrue(ls.output().contains("a.py"));

        ToolResult grep = fileOps.callTool("Grep", Map.of("pattern", "print"), CTX);
        assertFalse(grep.isError());
        assertTrue(grep.output().contains("a.py:1"));
    }

    private static final class StubExecutionRuntime implements ExecutionRuntime {
        String lastSessionId;
        String lastCommand;
        ExecuteResult nextExecuteResult = new ExecuteResult("Python 3.12.4\n", 0, false, false);

        @Override
        public String containerWorkspacePath() {
            return "/workspace";
        }

        @Override
        public SandboxStatus status() {
            return new SandboxStatus("docker", true, "python:3.12-slim", "bridge", "/tmp/ws", 1, "ok");
        }

        @Override
        public void dropSession(String sessionId, boolean deleteWorkspaceFiles) {
        }

        @Override
        public ExecuteResult runCommand(String sessionId, String command, String cwd, Duration timeout, Map<String, String> env) {
            this.lastSessionId = sessionId;
            this.lastCommand = command;
            return nextExecuteResult;
        }

        @Override
        public ReadResult readFile(String sessionId, String path, int offset, int limit) {
            return new ReadResult(path, "     1\tprint(1)", 1, 1, 1, false);
        }

        @Override
        public WriteResult writeFile(String sessionId, String path, String content) {
            return new WriteResult(path, content.length());
        }

        @Override
        public WriteResult writeBytes(String sessionId, String path, byte[] bytes) {
            return new WriteResult(path, bytes.length);
        }

        @Override
        public EditResult editFile(String sessionId, String path, String oldText, String newText) {
            return new EditResult(path, 1);
        }

        @Override
        public List<LsEntry> listDirectory(String sessionId, String path) {
            return List.of(new LsEntry("a.py", false, 8));
        }

        @Override
        public List<GrepMatch> grep(String sessionId, String pattern, String path, String includeGlob, int maxMatches) {
            return List.of(new GrepMatch("a.py", 1, "print(1)"));
        }
    }
}
