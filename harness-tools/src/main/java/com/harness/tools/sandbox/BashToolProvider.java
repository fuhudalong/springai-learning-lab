package com.harness.tools.sandbox;

import com.harness.core.model.sandbox.ExecuteResult;
import com.harness.core.model.tool.ToolCallContext;
import com.harness.core.model.tool.ToolResult;
import com.harness.core.model.tool.ToolSpec;
import com.harness.core.spi.ExecutionRuntime;
import com.harness.core.spi.ToolProvider;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;
import java.util.Map;

/**
 * 沙盒 Shell 命令执行工具提供方（无状态单例 Bean，只依赖 {@link ExecutionRuntime} SPI，不感知底层 Docker 实现；
 * 对标 ba/host/tool_host/bash.py）。
 */
@Component
public class BashToolProvider implements ToolProvider {

    public static final String PROVIDER_NAME = "bash";
    public static final String TOOL_BASH = "Bash";

    private static final int DEFAULT_TIMEOUT_MS = 120_000;
    private static final int MAX_TIMEOUT_MS = 300_000;

    private static final String BASH_SCHEMA = """
            {
              "type": "object",
              "properties": {
                "command": {
                  "type": "string",
                  "description": "要在当前会话隔离沙盒内执行的 shell 命令（工作目录默认 /workspace）"
                },
                "description": {
                  "type": "string",
                  "description": "必填：用一句话简洁说明这条命令的目的（例如：运行数据分析脚本统计各省均值）"
                },
                "cwd": {
                  "type": "string",
                  "description": "可选：工作目录相对路径（相对 /workspace，默认 '.'）"
                },
                "timeoutMs": {
                  "type": "integer",
                  "description": "可选：单次执行超时毫秒数（默认 120000，最大 300000）"
                }
              },
              "required": ["command", "description"]
            }
            """;

    private static final List<ToolSpec> SPECS = List.of(
            ToolSpec.of(
                    TOOL_BASH,
                    "沙盒终端执行",
                    "在当前会话专属的隔离沙盒容器（/workspace）中执行 Shell / Python 命令，用于运行脚本、安装包、数据处理或验证结果。"
                            + "查看纯文本文件请优先使用 Read 工具，不要滥用 Bash。",
                    BASH_SCHEMA
            )
    );

    private final ExecutionRuntime runtime;

    public BashToolProvider(ExecutionRuntime runtime) {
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
        if (!TOOL_BASH.equals(localToolName)) {
            return ToolResult.error("bash 提供方不支持工具 [" + localToolName + "]");
        }
        String command = strArg(arguments, "command");
        if (command.isEmpty()) {
            return ToolResult.error("command 参数不能为空。");
        }
        String description = strArg(arguments, "description");
        if (description.isEmpty()) {
            return ToolResult.error(
                    "description 参数必填：本次调用漏填了 description 字段，请补上一句话说明这条命令要做什么（command 和其他参数不用变），重新调用。"
            );
        }
        String cwd = strArg(arguments, "cwd");
        if (cwd.isEmpty()) {
            cwd = ".";
        }
        int timeoutMs = intArg(arguments, "timeoutMs", DEFAULT_TIMEOUT_MS, 1000, MAX_TIMEOUT_MS);
        String sessionId = context != null ? context.sessionId() : "default-session";

        try {
            ExecuteResult result = runtime.runCommand(
                    sessionId,
                    command,
                    cwd,
                    Duration.ofMillis(timeoutMs),
                    Map.of()
            );

            String body = result.output().isBlank() ? "(无输出)" : result.output();
            String formatted = "exitCode=" + result.exitCode()
                    + (result.timedOut() ? " (TIMED_OUT)" : "")
                    + "\n" + body;

            Map<String, Object> meta = Map.of(
                    "exitCode", result.exitCode(),
                    "timedOut", result.timedOut(),
                    "truncated", result.truncated(),
                    "description", description
            );

            if (result.isSuccess()) {
                return ToolResult.ok(formatted, meta);
            }
            return new ToolResult(formatted, true, meta, List.of());
        } catch (Exception ex) {
            return ToolResult.error("沙盒命令执行失败：" + ex.getMessage());
        }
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
