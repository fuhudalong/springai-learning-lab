package com.harness.runtime.context;

import com.harness.core.model.ContextBlock;
import com.harness.core.model.ContextRef;
import com.harness.core.model.sandbox.LsEntry;
import com.harness.core.spi.ContextProvider;
import com.harness.core.spi.ExecutionRuntime;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Optional;

/**
 * 会话工作区与沙盒环境动态上下文切片提供者（归位至 harness-runtime/context，严格与工具层解耦，
 * 对标 ba/host/workspace_context.py）。
 *
 * <p>向本轮 {@code <turn_context>} 注入极轻的当前工作区路径、顶层文件快照与用户 {@code @} 引用的工作区文件清单，
 * 避免每轮重复让模型先盲调 {@code ListDir}。</p>
 */
@Component
public class WorkspaceContextProvider implements ContextProvider {

    private static final int MAX_LISTED_ENTRIES = 30;

    private final ExecutionRuntime executionRuntime;

    public WorkspaceContextProvider(ExecutionRuntime executionRuntime) {
        this.executionRuntime = executionRuntime;
    }

    @Override
    public Optional<ContextBlock> provide(Request request) {
        if (request == null || request.sessionId() == null || request.sessionId().isBlank()) {
            return Optional.empty();
        }
        String wsPath = executionRuntime.containerWorkspacePath();
        List<LsEntry> entries;
        try {
            entries = executionRuntime.listDirectory(request.sessionId(), ".");
        } catch (Exception ex) {
            entries = List.of();
        }

        List<ContextRef> pinnedFiles = request.refsOfKind(ContextRef.KIND_WORKSPACE_FILE);

        StringBuilder sb = new StringBuilder("<workspace_context>\n");
        sb.append("当前会话专属隔离工作区路径：").append(escapeTag(wsPath)).append("（所有代码、数据与产出文件均保存在此目录）。\n");

        if (!pinnedFiles.isEmpty()) {
            sb.append("用户本轮显式引用了以下工作区文件（请优先使用 Read 工具查看）：\n");
            for (ContextRef ref : pinnedFiles) {
                sb.append("- ").append(escapeTag(ref.target())).append('\n');
            }
        }

        if (entries.isEmpty()) {
            sb.append("当前工作区为空。\n");
        } else {
            sb.append("工作区顶层文件快照（共 ").append(entries.size()).append(" 项");
            if (entries.size() > MAX_LISTED_ENTRIES) {
                sb.append("，仅展示前 ").append(MAX_LISTED_ENTRIES).append(" 项");
            }
            sb.append("）：\n");
            int limit = Math.min(entries.size(), MAX_LISTED_ENTRIES);
            for (int i = 0; i < limit; i++) {
                LsEntry e = entries.get(i);
                if (e.directory()) {
                    sb.append("- [DIR] ").append(escapeTag(e.name())).append("/\n");
                } else {
                    sb.append("- ").append(escapeTag(e.name())).append(" (").append(e.size()).append(" B)\n");
                }
            }
        }
        sb.append("</workspace_context>");
        return Optional.of(new ContextBlock("sandbox:workspace", null, sb.toString(), 40));
    }

    private static String escapeTag(String raw) {
        return raw == null ? "" : raw.replace("<", "&lt;").replace(">", "&gt;");
    }
}
