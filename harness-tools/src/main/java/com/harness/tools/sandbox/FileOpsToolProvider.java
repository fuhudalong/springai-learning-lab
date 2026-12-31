package com.harness.tools.sandbox;

import com.harness.core.model.sandbox.EditResult;
import com.harness.core.model.sandbox.GrepMatch;
import com.harness.core.model.sandbox.LsEntry;
import com.harness.core.model.sandbox.ReadResult;
import com.harness.core.model.tool.ToolCallContext;
import com.harness.core.model.tool.ToolResult;
import com.harness.core.model.tool.ToolSpec;
import com.harness.core.model.sandbox.WriteResult;
import com.harness.core.spi.ExecutionRuntime;
import com.harness.core.spi.ToolProvider;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;

/**
 * 会话工作区文件操作工具提供方（Read / Write / Edit / ListDir / Grep，无状态单例 Bean，
 * 对标 ba/host/tool_host/file_ops.py）。
 *
 * <p>严格只依赖 {@link ExecutionRuntime} SPI，所有路径自动限定在当前会话 {@code /workspace} 内。</p>
 */
@Component
public class FileOpsToolProvider implements ToolProvider {

    public static final String PROVIDER_NAME = "file_ops";
    public static final String TOOL_READ = "Read";
    public static final String TOOL_WRITE = "Write";
    public static final String TOOL_EDIT = "Edit";
    public static final String TOOL_LIST_DIR = "ListDir";
    public static final String TOOL_GREP = "Grep";

    private static final String READ_SCHEMA = """
            {
              "type": "object",
              "properties": {
                "path": { "type": "string", "description": "文件相对路径（如 src/app.py 或 /workspace/notes.md）" },
                "offset": { "type": "integer", "description": "可选：起始行偏移（0 开始，默认 0）" },
                "limit": { "type": "integer", "description": "可选：读取行数上限（默认 200，最大 1000）" }
              },
              "required": ["path"]
            }
            """;

    private static final String WRITE_SCHEMA = """
            {
              "type": "object",
              "properties": {
                "path": { "type": "string", "description": "目标纯文本文件路径（如 script.py、report.md；严禁写 .docx/.xlsx/.pdf 伪二进制）" },
                "content": { "type": "string", "description": "要写入的完整文本内容" }
              },
              "required": ["path", "content"]
            }
            """;

    private static final String EDIT_SCHEMA = """
            {
              "type": "object",
              "properties": {
                "path": { "type": "string", "description": "待修改文件路径" },
                "oldText": { "type": "string", "description": "文件中唯一匹配的原始文本片段（包含精确缩进与换行）" },
                "newText": { "type": "string", "description": "替换后的新文本片段" }
              },
              "required": ["path", "oldText", "newText"]
            }
            """;

    private static final String LIST_DIR_SCHEMA = """
            {
              "type": "object",
              "properties": {
                "path": { "type": "string", "description": "可选：要列出的工作区目录相对路径（默认 '.'）" }
              }
            }
            """;

    private static final String GREP_SCHEMA = """
            {
              "type": "object",
              "properties": {
                "pattern": { "type": "string", "description": "正则表达式或关键词" },
                "path": { "type": "string", "description": "可选：搜索起始文件或子目录（默认 '.'）" },
                "include": { "type": "string", "description": "可选：文件名通配过滤（如 *.py、*.md）" },
                "maxMatches": { "type": "integer", "description": "可选：最大返回命中条数（默认 50，最大 200）" }
              },
              "required": ["pattern"]
            }
            """;

    private static final List<ToolSpec> SPECS = List.of(
            ToolSpec.of(TOOL_READ, "读取工作区文件", "按行号范围读取当前会话 /workspace 内的纯文本文件内容。", READ_SCHEMA),
            ToolSpec.of(TOOL_WRITE, "写入工作区文件", "在当前会话 /workspace 内创建或覆写纯文本文件（代码、Markdown、CSV、JSON 等）。写入后沙盒容器立即可见。", WRITE_SCHEMA),
            ToolSpec.of(TOOL_EDIT, "局部编辑文件", "对工作区已有文件执行精确局部字符串替换（要求 oldText 唯一匹配）。", EDIT_SCHEMA),
            ToolSpec.of(TOOL_LIST_DIR, "列出工作区目录", "查看当前会话 /workspace 或指定子目录下的文件与文件夹列表。", LIST_DIR_SCHEMA),
            ToolSpec.of(TOOL_GREP, "搜索工作区文本", "在当前会话 /workspace 内按正则或关键词递归检索文本行。", GREP_SCHEMA)
    );

    private final ExecutionRuntime runtime;

    public FileOpsToolProvider(ExecutionRuntime runtime) {
        this.runtime = runtime;
    }

    @Override
    public String name() {
        return PROVIDER_NAME;
    }

    @Override
    public boolean isBuiltin() {
        return true;
    }

    @Override
    public List<ToolSpec> listTools() {
        return SPECS;
    }

    @Override
    public ToolResult callTool(String localToolName, Map<String, Object> arguments, ToolCallContext context) {
        String sessionId = context != null ? context.sessionId() : "default-session";
        try {
            return switch (localToolName) {
                case TOOL_READ -> handleRead(sessionId, arguments);
                case TOOL_WRITE -> handleWrite(sessionId, arguments);
                case TOOL_EDIT -> handleEdit(sessionId, arguments);
                case TOOL_LIST_DIR -> handleListDir(sessionId, arguments);
                case TOOL_GREP -> handleGrep(sessionId, arguments);
                default -> ToolResult.error("file_ops 提供方不支持工具 [" + localToolName + "]");
            };
        } catch (Exception ex) {
            return ToolResult.error(ex.getMessage() != null ? ex.getMessage() : "文件操作失败");
        }
    }

    private ToolResult handleRead(String sessionId, Map<String, Object> args) {
        String path = strArg(args, "path");
        if (path.isEmpty()) {
            return ToolResult.error("path 参数不能为空");
        }
        int offset = intArg(args, "offset", 0, 0, 1_000_000);
        int limit = intArg(args, "limit", 200, 1, 1000);
        ReadResult res = runtime.readFile(sessionId, path, offset, limit);

        StringBuilder sb = new StringBuilder();
        sb.append("文件: ").append(res.displayPath())
                .append("（共 ").append(res.totalLines()).append(" 行");
        if (res.totalLines() > 0 && res.endLine() >= res.startLine()) {
            sb.append("，当前第 ").append(res.startLine()).append("-").append(res.endLine()).append(" 行");
        }
        sb.append("）\n");
        sb.append(res.content().isEmpty() ? "(空内容)" : res.content());
        if (res.truncated()) {
            sb.append("\n... (后续还有内容，可传 offset=").append(res.endLine()).append(" 继续读取)");
        }
        return ToolResult.ok(sb.toString(), Map.of("path", res.displayPath(), "totalLines", res.totalLines()));
    }

    private ToolResult handleWrite(String sessionId, Map<String, Object> args) {
        String path = strArg(args, "path");
        if (path.isEmpty()) {
            return ToolResult.error("path 参数不能为空");
        }
        String content = args != null && args.get("content") != null ? String.valueOf(args.get("content")) : "";
        WriteResult res = runtime.writeFile(sessionId, path, content);
        return ToolResult.ok(
                "已写入工作区文件: " + res.displayPath() + "（" + res.bytesWritten() + " 字节）",
                Map.of("path", res.displayPath(), "bytesWritten", res.bytesWritten())
        );
    }

    private ToolResult handleEdit(String sessionId, Map<String, Object> args) {
        String path = strArg(args, "path");
        if (path.isEmpty()) {
            return ToolResult.error("path 参数不能为空");
        }
        String oldText = args != null && args.get("oldText") != null ? String.valueOf(args.get("oldText")) : "";
        String newText = args != null && args.get("newText") != null ? String.valueOf(args.get("newText")) : "";
        EditResult res = runtime.editFile(sessionId, path, oldText, newText);
        return ToolResult.ok(
                "已更新工作区文件: " + res.displayPath() + "（替换 " + res.replacements() + " 处）",
                Map.of("path", res.displayPath(), "replacements", res.replacements())
        );
    }

    private ToolResult handleListDir(String sessionId, Map<String, Object> args) {
        String path = strArg(args, "path");
        if (path.isEmpty()) {
            path = ".";
        }
        List<LsEntry> entries = runtime.listDirectory(sessionId, path);
        if (entries.isEmpty()) {
            return ToolResult.ok("目录 " + path + " 当前为空。", Map.of("count", 0));
        }
        StringBuilder sb = new StringBuilder("目录 ").append(path).append(" 共 ").append(entries.size()).append(" 项：\n");
        for (LsEntry e : entries) {
            if (e.directory()) {
                sb.append("- [DIR]  ").append(e.name()).append("/\n");
            } else {
                sb.append("- [FILE] ").append(e.name()).append(" (").append(e.size()).append(" B)\n");
            }
        }
        return ToolResult.ok(sb.toString().trim(), Map.of("count", entries.size()));
    }

    private ToolResult handleGrep(String sessionId, Map<String, Object> args) {
        String pattern = strArg(args, "pattern");
        if (pattern.isEmpty()) {
            return ToolResult.error("pattern 参数不能为空");
        }
        String path = strArg(args, "path");
        if (path.isEmpty()) {
            path = ".";
        }
        String include = strArg(args, "include");
        int maxMatches = intArg(args, "maxMatches", 50, 1, 200);
        List<GrepMatch> matches = runtime.grep(sessionId, pattern, path, include, maxMatches);
        if (matches.isEmpty()) {
            return ToolResult.ok("未在 " + path + " 中找到匹配「" + pattern + "」的内容。", Map.of("matchCount", 0));
        }
        StringBuilder sb = new StringBuilder("共命中 ").append(matches.size()).append(" 处：\n");
        for (GrepMatch m : matches) {
            sb.append(m.displayPath()).append(":").append(m.lineNumber()).append(": ").append(m.line()).append('\n');
        }
        return ToolResult.ok(sb.toString().trim(), Map.of("matchCount", matches.size()));
    }

    private static String strArg(Map<String, Object> args, String key) {
        if (args == null || args.get(key) == null) {
            return "";
        }
        return String.valueOf(args.get(key)).trim();
    }

    private static int intArg(Map<String, Object> args, String key, int defaultVal, int min, int max) {
        if (args == null || args.get(key) == null) {
            return defaultVal;
        }
        Object raw = args.get(key);
        int val = defaultVal;
        if (raw instanceof Number n) {
            val = n.intValue();
        } else {
            try {
                val = Integer.parseInt(String.valueOf(raw).trim());
            } catch (NumberFormatException ignored) {
                val = defaultVal;
            }
        }
        return Math.max(min, Math.min(max, val));
    }
}
