package com.learning.ai.core.agent;

import com.learning.ai.core.model.AgentEvent;

import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * 单次 Agent 运行的上下文参数包（包级私有，消除内部方法 5~6 个参数的长参数列表）。
 */
record RunContext(
        String sessionId,
        String runId,
        String agentName,
        int maxSteps,
        BooleanSupplier cancelCheck,
        Consumer<AgentEvent> eventSink
) {
    /** 检查外部是否已发出取消信号（例如用户关闭网页或 SSE 超时断开） */
    boolean isCancelled() {
        return cancelCheck != null && cancelCheck.getAsBoolean();
    }

    /** 向前端 SSE 通道发射一条实时事件（自动打上 agentName 标签区分主/子智能体） */
    void emit(AgentEvent event) {
        if (eventSink != null && event != null) {
            eventSink.accept(event.agent() == null ? event.withAgent(agentName) : event);
        }
    }
}
