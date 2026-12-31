package com.harness.runtime.sandbox;

import com.harness.core.model.tool.ApprovalResult;
import com.harness.core.model.tool.ToolCallContext;
import com.harness.core.spi.ToolApproval;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 沙盒高危命令执行前安全审批守卫（实现 {@link ToolApproval} SPI，对标 ba/host/tool_approval.py）。
 *
 * <p>在调用 {@code Bash} 工具前拦截明显破坏性、逃逸探测或资源耗尽类命令，
 * 未来可直接在此处扩展为「命中高危策略返回 ASK_USER 暂停并等待前端人工审批」。</p>
 */
@Component
public class SandboxToolApproval implements ToolApproval {

    private record Rule(Pattern pattern, String reason) {
    }

    private static final List<Rule> DENY_RULES = List.of(
            new Rule(Pattern.compile("(?i)(?:^|[;&|\\s])rm\\s+-[a-z]*r[a-z]*f[a-z]*\\s+/(?:\\s|$|\\*)"), "禁止删除容器根目录 (rm -rf /)"),
            new Rule(Pattern.compile(":\\(\\)\\s*\\{\\s*:\\|:\\s*&\\s*\\}\\s*;\\s*:"), "检测到 Fork 炸弹模式，已拦截"),
            new Rule(Pattern.compile("(?i)(?:^|[;&|\\s])(?:mkfs\\.|dd\\s+[^\\n]*of=/dev/)"), "禁止直接写入块设备或格式化磁盘"),
            new Rule(Pattern.compile("(?i)(?:/var/run/docker\\.sock|nsenter\\b|/proc/1/root)"), "检测到容器逃逸探测行为，已拦截"),
            new Rule(Pattern.compile("(?i)(?:^|[;&|\\s])(?:shutdown|reboot|halt|poweroff)(?:\\s|$)"), "禁止执行系统关机/重启指令")
    );

    @Override
    public ApprovalResult check(String runtimeName, Map<String, Object> arguments, ToolCallContext context) {
        if (!isBashTool(runtimeName)) {
            return ApprovalResult.approve();
        }
        String command = arguments != null && arguments.get("command") != null
                ? String.valueOf(arguments.get("command"))
                : "";
        if (command.isBlank()) {
            return ApprovalResult.approve();
        }

        for (Rule rule : DENY_RULES) {
            if (rule.pattern().matcher(command).find()) {
                return ApprovalResult.deny("安全守卫已拦截该 Bash 命令：" + rule.reason());
            }
        }
        return ApprovalResult.approve();
    }

    /**
     * 兼容 ToolRegistry 内部标准运行时名（{@code bash:Bash}）、MCP 风格名（{@code bash__Bash}）及短名（{@code Bash}）。
     */
    private static boolean isBashTool(String runtimeName) {
        if (runtimeName == null || runtimeName.isBlank()) {
            return false;
        }
        String name = runtimeName.trim();
        return "Bash".equals(name)
                || "bash:Bash".equals(name)
                || "bash__Bash".equals(name)
                || name.endsWith(":Bash");
    }
}
