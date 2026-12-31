package com.harness.core.model;

/**
 * 显式 Agent 核心循环向外发射的纯通用结构化事件契约（前后端 SSE 一一对应，零业务领域耦合）。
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
        String agent
) {
    /** 附加当前发射该事件的智能体名称（main 或子智能体名），便于前端缩进与徽章区分 */
    public AgentEvent withAgent(String agentName) {
        return new AgentEvent(type, seq, step, maxSteps, tool, args, result, durationMs, reply, agentName);
    }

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

    /** 通知前端实时刷新任务进度清单（每次全量覆盖 steps JSON） */
    public static AgentEvent planUpdate(String planJson) {
        return new AgentEvent("plan_update", null, null, null, null, null, planJson, null, null, null);
    }

    public static AgentEvent toolResult(
            int step,
            int maxSteps,
            String tool,
            String result,
            long durationMs
    ) {
        return new AgentEvent("tool_result", null, step, maxSteps, tool, null, result, durationMs, null, null);
    }

    /**
     * 推送工具返回的多模态媒体附件（例如 MCP ImageContent 截屏），供前端在执行轨迹中实时渲染图像缩略图。
     *
     * @param mediaJson JSON 字符串：{"mimeType":"image/jpeg","base64Data":"...","label":"..."}
     */
    public static AgentEvent toolMedia(int step, int maxSteps, String tool, String mediaJson) {
        return new AgentEvent("tool_media", null, step, maxSteps, tool, null, mediaJson, null, null, null);
    }

    /**
     * 通知前端上下文自动/手动压缩已完成（args 携带 JSON 统计，result 携带压缩后的摘要文本）。
     */
    public static AgentEvent compaction(Long seq, String statsJson, String summary) {
        return new AgentEvent("compaction", seq, null, null, "compactor", statsJson, summary, null, null, null);
    }

    /**
     * 推送单步 LLM 推理的精确指标（TTFT、模型耗时、Prompt/Completion/Cached Tokens），供前端实时渲染瀑布流与累计用量。
     *
     * @param metricsJson JSON 字符串：{"firstTokenMs":...,"llmLatencyMs":...,"promptTokens":...,"completionTokens":...,"totalTokens":...,"cachedTokens":...,"hasToolCalls":...,"modelName":...}
     */
    public static AgentEvent stepMetrics(int step, int maxSteps, long llmLatencyMs, String metricsJson) {
        return new AgentEvent("step_metrics", null, step, maxSteps, null, metricsJson, null, llmLatencyMs, null, null);
    }

    public static AgentEvent finalReply(Long seq, int stepsUsed, int maxSteps, String reply) {
        return new AgentEvent("final", seq, stepsUsed, maxSteps, null, null, null, null, reply, null);
    }

    public static AgentEvent error(String message) {
        return new AgentEvent("error", null, null, null, null, null, message, null, null, null);
    }
}
