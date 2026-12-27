package com.learning.ai.server.controller;

import com.learning.ai.host.run.AgentRunService;
import com.learning.ai.core.agent.GeoAgentEngine;
import com.learning.ai.core.model.AgentEvent;
import com.learning.ai.server.dto.ChatRequest;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.Map;

/**
 * GeoAI 接口入口：供前端 Cesium 页面调用。
 * 所有运行锁、runId 与取消信号统一交由 AgentRunService 管理。
 */
@RestController
@RequestMapping("/api/geo")
public class GeoAiController {

    private final AgentRunService agentRunService;

    public GeoAiController(AgentRunService agentRunService) {
        this.agentRunService = agentRunService;
    }

    @PostMapping(value = "/agent/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public ResponseEntity<?> streamAgent(@Valid @RequestBody ChatRequest request) {
        String sessionId = request.effectiveSessionId();
        String message = request.message();

        // 同一会话并发互斥：如果上一轮还在跑，立刻返回 409 Conflict 防止写乱记忆
        AgentRunService.RunHandle handle = agentRunService.tryAcquire(sessionId);
        if (handle == null) {
            return ResponseEntity.status(HttpStatus.CONFLICT)
                    .body(Map.of("message", "当前会话正在执行任务，请等待本轮完成后再发送。"));
        }

        SseEmitter emitter = new SseEmitter(120_000L);
        // 浏览器关闭、超时或连接出错时，立刻标记取消标志，通知引擎下一轮刹车
        emitter.onCompletion(() -> agentRunService.cancel(handle));
        emitter.onTimeout(() -> agentRunService.cancel(handle));
        emitter.onError(ex -> agentRunService.cancel(handle));

        Thread.startVirtualThread(() -> {
            try {
                agentRunService.execute(handle, message, GeoAgentEngine.DEFAULT_MAX_STEPS, event -> {
                    if (handle.cancelled().get()) {
                        throw new IllegalStateException("任务已取消（客户端断开或超时）");
                    }
                    try {
                        emitter.send(event);
                    } catch (IOException ioEx) {
                        agentRunService.cancel(handle);
                        throw new IllegalStateException("SSE 推送失败（客户端可能已断开）", ioEx);
                    }
                });
                emitter.complete();
            } catch (Exception ex) {
                if (!handle.cancelled().get()) {
                    try {
                        emitter.send(AgentEvent.error(ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName()));
                    } catch (IOException ignored) {
                        // 客户端已断开，忽略补发错误
                    }
                }
                emitter.completeWithError(ex);
            }
        });

        return ResponseEntity.ok(emitter);
    }
}
