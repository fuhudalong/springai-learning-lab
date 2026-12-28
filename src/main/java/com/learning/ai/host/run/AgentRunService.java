package com.learning.ai.host.run;

import com.learning.ai.core.model.AgentEvent;
import com.learning.ai.core.model.GeoAgentResponse;
import com.learning.ai.host.agent.MainGeoAgent;
import com.learning.ai.host.session.SessionHistoryService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * 轻量运行治理服务（orchestrator 的最小雏形，位于 Controller 与 GeoAgentEngine 之间）。
 *
 * 职责：
 * 1. 同一 sessionId 并发互斥（冲突时由 Controller 返回 409 Conflict）；
 * 2. 绑定 runId 与取消标志 AtomicBoolean，SSE 断开/超时时及时刹车；
 * 3. 确保 chat_session 记录存在并更新最近活跃时间与默认标题。
 */
@Service
public class AgentRunService {

    private static final Logger log = LoggerFactory.getLogger(AgentRunService.class);

    public record RunHandle(String runId, String sessionId, AtomicBoolean cancelled) {
    }

    private final MainGeoAgent mainGeoAgent;
    private final SessionHistoryService sessionHistoryService;
    private final ClientToolBroker clientToolBroker;
    private final ConcurrentHashMap<String, RunHandle> activeRuns = new ConcurrentHashMap<>();

    public AgentRunService(
            MainGeoAgent mainGeoAgent,
            SessionHistoryService sessionHistoryService,
            ClientToolBroker clientToolBroker
    ) {
        this.mainGeoAgent = mainGeoAgent;
        this.sessionHistoryService = sessionHistoryService;
        this.clientToolBroker = clientToolBroker;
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
            clientToolBroker.cancelRun(handle.runId());
        }
    }

    public GeoAgentResponse execute(
            RunHandle handle,
            String message,
            String modelEndpointId,
            String thinkingLevel,
            List<String> kbIds,
            Consumer<AgentEvent> eventSink
    ) {
        return execute(handle, message, MainGeoAgent.DEFAULT_MAX_STEPS, modelEndpointId, thinkingLevel, kbIds, eventSink);
    }

    public GeoAgentResponse execute(
            RunHandle handle,
            String message,
            int maxSteps,
            String modelEndpointId,
            String thinkingLevel,
            List<String> kbIds,
            Consumer<AgentEvent> eventSink
    ) {
        try {
            sessionHistoryService.ensureSession(handle.sessionId(), message);
            return mainGeoAgent.run(
                    handle.sessionId(),
                    handle.runId(),
                    message,
                    maxSteps,
                    modelEndpointId,
                    thinkingLevel,
                    kbIds,
                    handle.cancelled()::get,
                    eventSink
            );
        } finally {
            activeRuns.remove(handle.sessionId(), handle);
        }
    }
}
