package com.harness.runtime.orchestrator;

import com.harness.core.model.AgentEvent;
import com.harness.core.model.AgentRunResult;
import com.harness.core.model.ContextRef;
import com.harness.runtime.session.SessionHistoryService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * 纯通用运行时治理服务（同会话并发互斥 409 + runId + 取消信号 + 会话懒创建）。
 */
@Service
public class AgentRunService {

    private static final Logger log = LoggerFactory.getLogger(AgentRunService.class);

    public record RunHandle(String runId, String sessionId, AtomicBoolean cancelled) {
    }

    private final AgentOrchestrator orchestrator;
    private final SessionHistoryService sessionHistoryService;
    private final ConcurrentHashMap<String, RunHandle> activeRuns = new ConcurrentHashMap<>();

    public AgentRunService(
            AgentOrchestrator orchestrator,
            SessionHistoryService sessionHistoryService
    ) {
        this.orchestrator = orchestrator;
        this.sessionHistoryService = sessionHistoryService;
    }

    public RunHandle tryAcquire(String sessionId) {
        String runId = UUID.randomUUID().toString().substring(0, 8);
        RunHandle candidate = new RunHandle(runId, sessionId, new AtomicBoolean(false));
        RunHandle existing = activeRuns.putIfAbsent(sessionId, candidate);
        if (existing != null) {
            return null;
        }
        return candidate;
    }

    public void cancel(RunHandle handle) {
        if (handle != null && handle.cancelled().compareAndSet(false, true)) {
            log.info("[Run] 收到取消信号 session={} runId={}", handle.sessionId(), handle.runId());
        }
    }

    /** 释放同会话互斥锁（供撤回 / 手动压缩等短事务互斥保护使用） */
    public void release(RunHandle handle) {
        if (handle != null) {
            activeRuns.remove(handle.sessionId(), handle);
        }
    }

    public AgentRunResult execute(
            RunHandle handle,
            String message,
            String modelEndpointId,
            String thinkingLevel,
            List<ContextRef> contextRefs,
            Consumer<AgentEvent> eventSink
    ) {
        return execute(handle, message, AgentOrchestrator.DEFAULT_MAX_STEPS, modelEndpointId, thinkingLevel, contextRefs, eventSink);
    }

    public AgentRunResult execute(
            RunHandle handle,
            String message,
            int maxSteps,
            String modelEndpointId,
            String thinkingLevel,
            List<ContextRef> contextRefs,
            Consumer<AgentEvent> eventSink
    ) {
        try {
            sessionHistoryService.ensureSession(handle.sessionId(), message);
            return orchestrator.run(
                    handle.sessionId(),
                    handle.runId(),
                    message,
                    maxSteps,
                    modelEndpointId,
                    thinkingLevel,
                    contextRefs,
                    handle.cancelled()::get,
                    eventSink
            );
        } finally {
            activeRuns.remove(handle.sessionId(), handle);
        }
    }
}
