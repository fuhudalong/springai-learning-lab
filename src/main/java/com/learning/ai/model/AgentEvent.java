package com.learning.ai.model;

import java.util.List;

/**
 * 显式 Agent 核心循环向外发射的结构化事件契约（前后端 SSE 一一对应）。
 *
 * seq 为该事件在 agent_history 表中的线性序号（前端用于“撤回到第 N 步”）。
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
