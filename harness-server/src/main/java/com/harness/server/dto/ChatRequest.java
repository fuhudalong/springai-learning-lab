package com.harness.server.dto;

import com.harness.core.model.ContextRef;
import jakarta.validation.constraints.NotBlank;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 统一对话请求 DTO。
 *
 * @param sessionId       会话 ID，用于多轮对话记忆隔离
 * @param message         用户输入的问题
 * @param modelEndpointId 可选：前端指定的模型端点 ID（为空时按默认 SMART 路由）
 * @param thinkingLevel   可选：思考深度档位（low / medium / high）
 * @param contextRefs     推荐：通用强类型外部上下文引用列表（支持 kb / mcp_resource / workspace_file 等任意外部源）
 * @param kbIds           兼容旧前端快捷字段：自动归一化为 {@code ContextRef(kind="kb", target=...)}
 */
public record ChatRequest(
        String sessionId,
        @NotBlank(message = "message 不能为空") String message,
        String modelEndpointId,
        String thinkingLevel,
        List<ContextRef> contextRefs,
        List<String> kbIds
) {
    public String effectiveSessionId() {
        return (sessionId == null || sessionId.isBlank()) ? "default-session" : sessionId;
    }

    /** 将通用 contextRefs 与兼容字段 kbIds 合并去重为统一的强类型引用列表 */
    public List<ContextRef> effectiveContextRefs() {
        List<ContextRef> merged = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();

        if (contextRefs != null) {
            for (ContextRef ref : contextRefs) {
                if (ref != null && seen.add(ref.kind() + "::" + ref.target())) {
                    merged.add(ref);
                }
            }
        }
        if (kbIds != null) {
            for (String kbId : kbIds) {
                if (kbId != null && !kbId.isBlank()) {
                    ContextRef ref = ContextRef.kb(kbId);
                    if (seen.add(ref.kind() + "::" + ref.target())) {
                        merged.add(ref);
                    }
                }
            }
        }
        return List.copyOf(merged);
    }
}
