package com.learning.ai.controller;

import com.learning.ai.agent.GeoAgentEngine;
import com.learning.ai.model.AgentEvent;
import com.learning.ai.model.ChatRequest;
import com.learning.ai.model.GeoAgentResponse;
import com.learning.ai.model.MapAction;
import com.learning.ai.service.GeoAiService;
import jakarta.validation.Valid;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;

/**
 * GeoAI 接口入口：供前端 Cesium 页面调用。
 */
@RestController
@RequestMapping("/api/geo")
public class GeoAiController {

    private final GeoAiService geoAiService;
    private final GeoAgentEngine geoAgentEngine;

    public GeoAiController(GeoAiService geoAiService, GeoAgentEngine geoAgentEngine) {
        this.geoAiService = geoAiService;
        this.geoAgentEngine = geoAgentEngine;
    }

    /**
     * W1 单指令接口（保留对比）：
     * { "sessionId": "map-1", "message": "飞到杭州西湖，标一个青色点，拉近到3000米" }
     */
    @PostMapping("/command")
    public MapAction command(@Valid @RequestBody ChatRequest request) {
        return geoAiService.parseCommand(request.effectiveSessionId(), request.message());
    }

    /**
     * W2 多工具 Agent 接口（同步返回最终总结 + 全部动作队列）：
     * { "sessionId": "geo-agent-1", "message": "标出北京故宫和上海东方明珠，连一条青色线，算一下直线距离，拉远看清整条线" }
     */
    @PostMapping("/agent")
    public GeoAgentResponse agent(@Valid @RequestBody ChatRequest request) {
        return geoAiService.runAgent(request.effectiveSessionId(), request.message());
    }

    /**
     * W2 进阶：显式 Agent 循环流式接口（SSE 实时推送每一步思考、工具调用、工具结果与即时地图动作）。
     * 使用 Java 21 虚拟线程异步驱动 GeoAgentEngine，避免阻塞 Servlet 请求线程。
     */
    @PostMapping(value = "/agent/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter streamAgent(@Valid @RequestBody ChatRequest request) {
        SseEmitter emitter = new SseEmitter(120_000L);
        String sessionId = request.effectiveSessionId();
        String message = request.message();

        Thread.startVirtualThread(() -> {
            try {
                geoAgentEngine.run(sessionId, message, GeoAgentEngine.DEFAULT_MAX_STEPS, event -> {
                    try {
                        emitter.send(event);
                    } catch (IOException ioEx) {
                        throw new IllegalStateException("SSE 推送失败（客户端可能已断开）", ioEx);
                    }
                });
                emitter.complete();
            } catch (Exception ex) {
                try {
                    emitter.send(AgentEvent.error(ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName()));
                } catch (IOException ignored) {
                    // 客户端已断开，忽略补发错误
                }
                emitter.completeWithError(ex);
            }
        });

        return emitter;
    }
}
