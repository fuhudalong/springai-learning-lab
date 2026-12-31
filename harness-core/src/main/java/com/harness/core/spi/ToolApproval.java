package com.harness.core.spi;

import com.harness.core.model.tool.ApprovalResult;
import com.harness.core.model.tool.ToolCallContext;

import java.util.Map;

/**
 * 工具执行前审批 SPI（对标 ba/core/protocols/tool_host.py ToolApproval）。
 *
 * <p>后续接入 Docker 沙盒高危命令拦截、死循环护栏或人工确认弹窗时，直接注入实现即可，无需改动循环引擎。</p>
 */
@FunctionalInterface
public interface ToolApproval {

    ApprovalResult check(String runtimeName, Map<String, Object> arguments, ToolCallContext context);

    /** 默认全部放行策略 */
    static ToolApproval allowAll() {
        return (runtimeName, arguments, context) -> ApprovalResult.approve();
    }
}
