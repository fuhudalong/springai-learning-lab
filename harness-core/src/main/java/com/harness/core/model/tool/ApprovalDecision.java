package com.harness.core.model.tool;

/**
 * 工具执行前权限审批决策枚举（对标 ba/core/protocols/tool_host.py ApprovalDecision）。
 */
public enum ApprovalDecision {
    /** 放行执行 */
    APPROVE,
    /** 直接拒绝，将 reason 作为错误工具结果喂回大模型自愈 */
    DENY,
    /** 挂起等待人工确认（预留给后续 HITL 交互审批流程） */
    ASK_USER
}
