package com.harness.server.controller;

import com.harness.core.model.AgentEvent;
import com.harness.runtime.orchestrator.AgentRunService;
import com.harness.server.dto.ChatRequest;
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
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 通用 Agent SSE 流式入口（替代旧的 GeoAiController，零特定业务领域耦合）。
 * 所有运行锁、runId 与取消信号统一交由 {@link AgentRunService} 管理。
 */
@RestController
@RequestMapping("/api/agent")
public class AgentController {

    private final AgentRunService agentRunService;

    public AgentController(AgentRunService agentRunService) {
        this.agentRunService = agentRunService;
    }

    @PostMapping(value = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public ResponseEntity<?> streamAgent(@Valid @RequestBody ChatRequest request) {
        String sessionId = request.effectiveSessionId();
        String message = request.message();

        // 同一会话并发互斥：如果上一轮还在跑，立刻返回 409 Conflict 防止写乱记忆
        AgentRunService.RunHandle handle = agentRunService.tryAcquire(sessionId);
        if (handle == null) {
            return ResponseEntity.status(HttpStatus.CONFLICT)
                    .body(Map.of("message", "当前会话正在执行任务，请等待本轮完成后再发送。"));
        }

        // 放宽 SSE 超时至 10 分钟，避免深度思考模型（如 Qwen3 / DeepSeek-R1）复杂多步推理被误杀
        SseEmitter emitter = new SseEmitter(600_000L);
        AtomicBoolean completedNormally = new AtomicBoolean(false);
        emitter.onCompletion(() -> {
            if (!completedNormally.get()) {
                agentRunService.cancel(handle);
            }
        });
        emitter.onTimeout(() -> agentRunService.cancel(handle));
        emitter.onError(ex -> agentRunService.cancel(handle));

        Thread.startVirtualThread(() -> {
            try {
                agentRunService.execute(
                        handle,
                        message,
                        request.modelEndpointId(),
                        request.thinkingLevel(),
                        request.effectiveContextRefs(),
                        event -> {
                            if (handle.cancelled().get()) {
                                throw new IllegalStateException("任务已取消（客户端断开或超时）");
                            }
                            try {
                                emitter.send(event);
                            } catch (IOException ioEx) {
                                agentRunService.cancel(handle);
                                throw new IllegalStateException("SSE 推送失败（客户端可能已断开）", ioEx);
                            }
                        }
                );
                completedNormally.set(true);
                emitter.complete();
            } catch (Exception ex) {
                if (handle.cancelled().get()) {
                    emitter.complete();
                    return;
                }
                try {
                    emitter.send(AgentEvent.error(ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName()));
                } catch (IOException ignored) {
                    // 客户端已断开，忽略补发错误
                }
                emitter.completeWithError(ex);
            }
        });

        return ResponseEntity.ok(emitter);
    }
}
