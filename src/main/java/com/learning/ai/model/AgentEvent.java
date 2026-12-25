package com.learning.ai.model;

import java.util.List;

/**
 * 显式 Agent 核心循环向外发射的结构化事件契约（前后端 SSE 一一对应）。
 *
 * 事件类型（type）：
 * - step_start  : 第 N 轮思考开始
 * - tool_call   : 模型决定调用某个工具（含参数 JSON）
 * - tool_result : Java 执行完工具并返回结果（含耗时、本次新产生的 MapAction，前端可立刻画上地球）
 * - final       : 循环正常结束或达到 maxSteps 上限（含最终回复）
 * - error       : 发生异常或超限终止
 */
public record AgentEvent(
        String type,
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
        return new AgentEvent("step_start", step, maxSteps, null, null, null, null, null, null);
    }

    public static AgentEvent toolCall(int step, int maxSteps, String tool, String args) {
        return new AgentEvent("tool_call", step, maxSteps, tool, args, null, null, null, null);
    }

    public static AgentEvent toolResult(
            int step,
            int maxSteps,
            String tool,
            String result,
            long durationMs,
            List<MapAction> actions
    ) {
        return new AgentEvent("tool_result", step, maxSteps, tool, null, result, durationMs, null, actions);
    }

    public static AgentEvent finalReply(int stepsUsed, int maxSteps, String reply, List<MapAction> actions) {
        return new AgentEvent("final", stepsUsed, maxSteps, null, null, null, null, reply, actions);
    }

    public static AgentEvent error(String message) {
        return new AgentEvent("error", null, null, null, null, message, null, null, null);
    }
}
