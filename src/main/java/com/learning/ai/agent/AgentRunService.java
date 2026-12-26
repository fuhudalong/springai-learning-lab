package com.learning.ai.agent;

import com.learning.ai.model.AgentEvent;
import com.learning.ai.model.GeoAgentResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * 轻量运行治理服务（orchestrator 的最小雏形，位于 Controller 与 GeoAgentEngine 之间）。
 *
 * 解决两个并发与生命周期坑：
 * 1. 同一 sessionId 连点两次发送时，拒绝并发执行（由 Controller 返回 409 Conflict），避免互相覆盖记忆；
 * 2. 绑定 runId 与取消标志 AtomicBoolean，当浏览器断开或 SSE 超时时能立刻通知循环刹车，不再白烧 Token。
 */
@Service
public class AgentRunService {

    private static final Logger log = LoggerFactory.getLogger(AgentRunService.class);

    public record RunHandle(String runId, String sessionId, AtomicBoolean cancelled) {
    }

    private final GeoAgentEngine engine;
    private final ConcurrentHashMap<String, RunHandle> activeRuns = new ConcurrentHashMap<>();

    public AgentRunService(GeoAgentEngine engine) {
        this.engine = engine;
    }

    /**
     * 尝试为指定会话申请运行锁；若该会话已有正在执行的任务，返回 null（调用方应返回 409）。
     */
    public RunHandle tryAcquire(String sessionId) {
        String runId = UUID.randomUUID().toString().substring(0, 8);
        RunHandle candidate = new RunHandle(runId, sessionId, new AtomicBoolean(false));
        RunHandle existing = activeRuns.putIfAbsent(sessionId, candidate);
        if (existing != null) {
            return null;
        }
        return candidate;
    }

    /**
     * 标记指定 run 为已取消（由 SSE onCompletion / onTimeout / onError 触发）。
     */
    public void cancel(RunHandle handle) {
        if (handle != null && handle.cancelled().compareAndSet(false, true)) {
            log.info("[Run] 收到取消信号 session={} runId={}", handle.sessionId(), handle.runId());
        }
    }

    /**
     * 执行 Agent 循环，并在 finally 中严格释放本 runId 持有的会话锁。
     */
    public GeoAgentResponse execute(
            RunHandle handle,
            String message,
            int maxSteps,
            Consumer<AgentEvent> eventSink
    ) {
        try {
            return engine.run(
                    handle.sessionId(),
                    message,
                    maxSteps,
                    handle.cancelled()::get,
                    eventSink
            );
        } finally {
            activeRuns.remove(handle.sessionId(), handle);
        }
    }
}
