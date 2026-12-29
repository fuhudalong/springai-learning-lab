package com.learning.ai.host.run;

import com.learning.ai.core.protocol.ClientToolDispatcher;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 宿主层客户端双向工具回传仲介（内存 CompletableFuture 表，初代单机 MVP 实现）。
 *
 * <p>安全校验：前端回传时必须同时匹配 {@code sessionId} 与 {@code runId}，
 * 防止过期页面或并发会话把结果错填到另一轮运行里。</p>
 */
@Service
public class ClientToolBroker implements ClientToolDispatcher {

    private static final Logger log = LoggerFactory.getLogger(ClientToolBroker.class);

    private record PendingCall(
            String callId,
            String sessionId,
            String runId,
            String toolName,
            CompletableFuture<String> future
    ) {
    }

    private final ConcurrentHashMap<String, PendingCall> pending = new ConcurrentHashMap<>();

    @Override
    public CompletableFuture<String> register(String callId, String sessionId, String runId, String toolName) {
        CompletableFuture<String> future = new CompletableFuture<>();
        pending.put(callId, new PendingCall(callId, sessionId, runId, toolName, future));
        return future;
    }

    @Override
    public void remove(String callId) {
        if (callId != null) {
            pending.remove(callId);
        }
    }

    @Override
    public void cancelRun(String runId) {
        if (runId == null || runId.isBlank()) {
            return;
        }
        for (Map.Entry<String, PendingCall> entry : pending.entrySet()) {
            PendingCall call = entry.getValue();
            if (runId.equals(call.runId()) && pending.remove(entry.getKey(), call)) {
                log.info("[ClientToolBroker] 运行取消，唤醒挂起调用 callId={} tool={}", call.callId(), call.toolName());
                call.future().cancel(true);
            }
        }
    }

    /**
     * 前端 POST /api/geo/agent/tool-result 回传结果时调用。
     * @return true 表示成功匹配并唤醒等待中的工具线程；false 表示 callId 不存在、已超时或 sessionId/runId 不匹配
     */
    public boolean complete(String sessionId, String runId, String callId, String result) {
        if (callId == null || callId.isBlank()) {
            return false;
        }
        PendingCall call = pending.get(callId);
        if (call == null) {
            log.warn("[ClientToolBroker] 忽略未知或已超时的回传 callId={}", callId);
            return false;
        }
        if (!call.sessionId().equals(sessionId) || !call.runId().equals(runId)) {
            log.warn("[ClientToolBroker] 回传归属校验失败 callId={} expected=({},{}) actual=({},{})",
                    callId, call.sessionId(), call.runId(), sessionId, runId);
            return false;
        }
        if (pending.remove(callId, call)) {
            return call.future().complete(result != null ? result : "");
        }
        return false;
    }
}
