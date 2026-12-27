package com.learning.ai.core.model;

import java.util.List;

/**
 * 显式 Agent 核心循环向外发射的结构化事件契约（前后端 SSE 一一对应）。
 *
 * 新增流式思考与打字机事件：
 * - thinking_delta：推理模型（reasoning_content / <think>）实时吐出的思考增量片段（存放在 result）
 * - thinking：单步完整思考结论（存放在 result；若 tool="pre_tool" 表示该步随后转入工具调用，前端清空正文草稿区）
 * - text_delta：模型正文实时打字机增量片段（存放在 reply）
 */
public record AgentEvent(
        String type,
        Long seq,
        Integer step,
        Integer maxSteps,
        String tool,
        String args,
        String result,
        Long durationMs,
        String reply,
        List<MapAction> actions
) {
    public static AgentEvent stepStart(int step, int maxSteps) {
        return new AgentEvent("step_start", null, step, maxSteps, null, null, null, null, null, null);
    }

    public static AgentEvent thinkingDelta(int step, int maxSteps, String delta) {
        return new AgentEvent("thinking_delta", null, step, maxSteps, null, null, delta, null, null, null);
    }

    public static AgentEvent thinking(int step, int maxSteps, String fullThought, long durationMs, boolean isPreTool) {
        return new AgentEvent(
                "thinking",
                null,
                step,
                maxSteps,
                isPreTool ? "pre_tool" : null,
                null,
                fullThought,
                durationMs,
                null,
                null
        );
    }

    public static AgentEvent textDelta(int step, int maxSteps, String delta) {
        return new AgentEvent("text_delta", null, step, maxSteps, null, null, null, null, delta, null);
    }

    public static AgentEvent toolCall(int step, int maxSteps, String tool, String args) {
        return new AgentEvent("tool_call", null, step, maxSteps, tool, args, null, null, null, null);
    }

    public static AgentEvent toolResult(
            int step,
            int maxSteps,
            String tool,
            String result,
            long durationMs,
            List<MapAction> actions
    ) {
        return new AgentEvent("tool_result", null, step, maxSteps, tool, null, result, durationMs, null, actions);
    }

    public static AgentEvent finalReply(Long seq, int stepsUsed, int maxSteps, String reply, List<MapAction> actions) {
        return new AgentEvent("final", seq, stepsUsed, maxSteps, null, null, null, null, reply, actions);
    }

    public static AgentEvent error(String message) {
        return new AgentEvent("error", null, null, null, null, null, message, null, null, null);
    }
}
