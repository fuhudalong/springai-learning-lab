package com.harness.core.model.tool;

import com.harness.core.model.AgentEvent;

import java.util.Map;
import java.util.function.Consumer;

/**
 * 单次工具调用时由运行时循环透传给 {@link com.harness.core.spi.ToolProvider} 的上下文快照
 * （对标 ba/core/runtime/types.py ToolCallContext）。
 *
 * <p>有了它之后，{@code PlanToolProvider}、{@code SandboxToolProvider} 等工具提供方全部可以是
 * <b>无状态单例</b>，彻底消灭“每次请求都 new 一批带状态工具对象”的耦合。</p>
 */
public record ToolCallContext(
        String sessionId,
        String runId,
        String agentName,
        String toolCallId,
        int step,
        Consumer<AgentEvent> eventSink,
        Map<String, Object> attributes
) {
    public ToolCallContext {
        attributes = attributes != null ? Map.copyOf(attributes) : Map.of();
    }

    /** 发射一条工具侧实时事件（例如 updatePlan 推送 plan_update） */
    public void emit(AgentEvent event) {
        if (eventSink != null && event != null) {
            eventSink.accept(event.agent() == null ? event.withAgent(agentName) : event);
        }
    }
}
