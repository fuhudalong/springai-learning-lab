package com.harness.runtime.context;

import com.harness.core.model.tool.ApprovalDecision;
import com.harness.core.model.tool.ApprovalResult;
import com.harness.core.model.ContextBlock;
import com.harness.core.model.ContextRef;
import com.harness.core.model.sandbox.EditResult;
import com.harness.core.model.sandbox.ExecuteResult;
import com.harness.core.model.sandbox.GrepMatch;
import com.harness.core.model.sandbox.LsEntry;
import com.harness.core.model.sandbox.ReadResult;
import com.harness.core.model.sandbox.SandboxStatus;
import com.harness.core.model.tool.ToolCallContext;
import com.harness.core.model.sandbox.WriteResult;
import com.harness.core.spi.ContextProvider;
import com.harness.core.spi.ExecutionRuntime;
import com.harness.runtime.sandbox.SandboxToolApproval;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 验证 WorkspaceContextProvider 的上下文切片渲染与 SandboxToolApproval 的高危命令拦截规则。
 */
class WorkspaceContextAndApprovalTest {

    @Test
    void workspaceContextRendersFilesAndPinnedRefs() {
        ExecutionRuntime stub = new ExecutionRuntime() {
            @Override public String containerWorkspacePath() { return "/workspace"; }
            @Override public SandboxStatus status() { return new SandboxStatus("docker", true, "python:3.12-slim", "bridge", "/tmp", 0, "ok"); }
            @Override public void dropSession(String sessionId, boolean deleteWorkspaceFiles) {}
            @Override public ExecuteResult runCommand(String sessionId, String command, String cwd, Duration timeout, Map<String, String> env) { return null; }
            @Override public ReadResult readFile(String sessionId, String path, int offset, int limit) { return null; }
            @Override public WriteResult writeFile(String sessionId, String path, String content) { return null; }
            @Override public WriteResult writeBytes(String sessionId, String path, byte[] bytes) { return null; }
            @Override public EditResult editFile(String sessionId, String path, String oldText, String newText) { return null; }
            @Override public List<LsEntry> listDirectory(String sessionId, String path) {
                return List.of(
                        new LsEntry("scripts", true, 0),
                        new LsEntry("sales.csv", false, 512)
                );
            }
            @Override public List<GrepMatch> grep(String sessionId, String pattern, String path, String includeGlob, int maxMatches) { return List.of(); }
        };

        WorkspaceContextProvider provider = new WorkspaceContextProvider(stub);
        ContextProvider.Request req = new ContextProvider.Request(
                "sess-1", "run-1", "分析一下 sales.csv",
                List.of(ContextRef.workspaceFile("sales.csv"))
        );

        Optional<ContextBlock> opt = provider.provide(req);
        assertTrue(opt.isPresent());
        String content = opt.get().content();
        assertTrue(content.contains("<workspace_context>"));
        assertTrue(content.contains("sales.csv"));
        assertTrue(content.contains("[DIR] scripts/"));
        assertTrue(content.contains("显式引用"));
    }

    @Test
    void sandboxApprovalBlocksDangerousBashCommandsAndAllowsSafeOnes() {
        SandboxToolApproval approval = new SandboxToolApproval();
        ToolCallContext ctx = new ToolCallContext("s1", "r1", "main", "tc1", 1, null, Map.of());

        // 真实运行期 DefaultToolRegistry 传入的 runtimeName 为 "bash:Bash"，必须同样生效
        ApprovalResult safe = approval.check("bash:Bash", Map.of("command", "python3 analyze.py"), ctx);
        assertEquals(ApprovalDecision.APPROVE, safe.decision());

        ApprovalResult rmRoot = approval.check("bash:Bash", Map.of("command", "rm -rf /"), ctx);
        assertEquals(ApprovalDecision.DENY, rmRoot.decision());

        ApprovalResult dockerSock = approval.check("bash:Bash", Map.of("command", "curl --unix-socket /var/run/docker.sock http://localhost/info"), ctx);
        assertEquals(ApprovalDecision.DENY, dockerSock.decision());

        ApprovalResult forkBomb = approval.check("Bash", Map.of("command", ":(){ :|:& };:"), ctx);
        assertEquals(ApprovalDecision.DENY, forkBomb.decision());

        ApprovalResult nonBash = approval.check("fileops:Read", Map.of("path", "notes.md"), ctx);
        assertEquals(ApprovalDecision.APPROVE, nonBash.decision());
    }
}
