package com.learning.ai.server.controller;

import com.learning.ai.host.run.AgentRunService;
import com.learning.ai.host.run.ClientToolBroker;
import com.learning.ai.core.model.AgentEvent;
import com.learning.ai.server.dto.ChatRequest;
import com.learning.ai.server.dto.ClientToolResultRequest;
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
 * GeoAI 接口入口：供前端 Cesium 页面调用。
 * 所有运行锁、runId 与取消信号统一交由 AgentRunService 管理。
 */
@RestController
@RequestMapping("/api/geo")
public class GeoAiController {

    private final AgentRunService agentRunService;
    private final ClientToolBroker clientToolBroker;

    public GeoAiController(AgentRunService agentRunService, ClientToolBroker clientToolBroker) {
        this.agentRunService = agentRunService;
        this.clientToolBroker = clientToolBroker;
    }

    /**
     * 客户端双向工具回传入口：前端执行完 Cesium 相机读取或截图后，POST 结果唤醒挂起的 Agent 工具线程。
     */
    @PostMapping("/agent/tool-result")
    public ResponseEntity<?> submitClientToolResult(@Valid @RequestBody ClientToolResultRequest request) {
        boolean matched = clientToolBroker.complete(
                request.sessionId(),
                request.runId(),
                request.callId(),
                request.result()
        );
        if (!matched) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .body(Map.of("ok", false, "message", "未找到对应的挂起调用（可能已超时或 runId/sessionId 不匹配）"));
        }
        return ResponseEntity.ok(Map.of("ok", true));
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

        // 放宽 SSE 超时至 10 分钟，避免深度思考模型（如 Qwen3 / DeepSeek-R1）复杂多步推理超 2 分钟被误杀
        SseEmitter emitter = new SseEmitter(600_000L);
        AtomicBoolean completedNormally = new AtomicBoolean(false);
        // 仅在异常断开/超时时触发取消，避免正常 emitter.complete() 误打「收到取消信号」日志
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
                        request.kbIds(),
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
                });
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
