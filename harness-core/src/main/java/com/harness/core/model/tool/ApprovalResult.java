package com.harness.core.model.tool;

import java.util.Map;

/**
 * {@link com.harness.core.spi.ToolApproval} 审批结果（支持放行、改写参数或拦截拒绝）。
 */
public record ApprovalResult(
        ApprovalDecision decision,
        String reason,
        Map<String, Object> modifiedArguments
) {
    private static final ApprovalResult APPROVED = new ApprovalResult(ApprovalDecision.APPROVE, "", null);

    public static ApprovalResult approve() {
        return APPROVED;
    }

    public static ApprovalResult approveWithArgs(Map<String, Object> modifiedArguments, String reason) {
        return new ApprovalResult(ApprovalDecision.APPROVE, reason != null ? reason : "", modifiedArguments);
    }

    public static ApprovalResult deny(String reason) {
        return new ApprovalResult(ApprovalDecision.DENY, reason != null ? reason : "工具调用已被安全策略拦截", null);
    }

    public static ApprovalResult askUser(String reason) {
        return new ApprovalResult(ApprovalDecision.ASK_USER, reason != null ? reason : "需要用户确认后继续", null);
    }
}
