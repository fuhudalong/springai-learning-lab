package com.harness.server.controller;

import com.harness.runtime.orchestrator.AgentRunService;
import com.harness.runtime.session.SessionHistoryService;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/**
 * 纯通用多会话管理、历史恢复、手动压缩与线性撤回接口（对写历史操作施加同会话互斥锁防并发写乱）。
 */
@RestController
@RequestMapping("/api/sessions")
public class SessionController {

    private final SessionHistoryService sessionHistoryService;
    private final AgentRunService agentRunService;

    public SessionController(
            SessionHistoryService sessionHistoryService,
            AgentRunService agentRunService
    ) {
        this.sessionHistoryService = sessionHistoryService;
        this.agentRunService = agentRunService;
    }

    @GetMapping
    public List<SessionHistoryService.SessionView> listSessions() {
        return sessionHistoryService.listSessions();
    }

    @GetMapping("/{sessionId}")
    public ResponseEntity<SessionHistoryService.SessionDetailView> getSessionDetail(
            @PathVariable String sessionId
    ) {
        SessionHistoryService.SessionDetailView detail = sessionHistoryService.loadSessionDetail(sessionId);
        return detail != null ? ResponseEntity.ok(detail) : ResponseEntity.notFound().build();
    }

    @PostMapping("/{sessionId}/rollback")
    public ResponseEntity<?> rollback(
            @PathVariable String sessionId,
            @RequestParam("seq") long targetSeq
    ) {
        AgentRunService.RunHandle lock = agentRunService.tryAcquire(sessionId);
        if (lock == null) {
            return ResponseEntity.status(HttpStatus.CONFLICT)
                    .body(Map.of("error", "当前会话正在执行任务，请等待本轮完成或手动停止后再撤回。"));
        }
        try {
            SessionHistoryService.SessionDetailView detail = sessionHistoryService.rollbackToSeq(sessionId, targetSeq);
            return detail != null ? ResponseEntity.ok(detail) : ResponseEntity.notFound().build();
        } finally {
            agentRunService.release(lock);
        }
    }

    @PostMapping("/{sessionId}/compact")
    public ResponseEntity<?> compact(
            @PathVariable String sessionId,
            @RequestParam(value = "keepRecentTurns", required = false) Integer keepRecentTurns
    ) {
        AgentRunService.RunHandle lock = agentRunService.tryAcquire(sessionId);
        if (lock == null) {
            return ResponseEntity.status(HttpStatus.CONFLICT)
                    .body(Map.of("error", "当前会话正在执行任务，请等待本轮完成后再压缩上下文。"));
        }
        try {
            SessionHistoryService.CompactSessionResponse resp = sessionHistoryService.compactSession(sessionId, keepRecentTurns);
            return resp != null ? ResponseEntity.ok(resp) : ResponseEntity.notFound().build();
        } finally {
            agentRunService.release(lock);
        }
    }

    @GetMapping("/{sessionId}/trace-export")
    public ResponseEntity<String> exportLatestTrace(
            @PathVariable String sessionId,
            @RequestParam(value = "format", defaultValue = "markdown") String format
    ) {
        String content = sessionHistoryService.exportLatestTrace(sessionId, format);
        if (content == null) {
            return ResponseEntity.notFound().build();
        }
        boolean isJson = "json".equalsIgnoreCase(format);
        String ext = isJson ? "json" : "md";
        MediaType mediaType = isJson
                ? MediaType.APPLICATION_JSON
                : MediaType.parseMediaType("text/markdown;charset=UTF-8");
        return ResponseEntity.ok()
                .contentType(mediaType)
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"trace_" + sessionId + "." + ext + "\"")
                .body(content);
    }

    @DeleteMapping("/{sessionId}")
    public ResponseEntity<Void> deleteSession(@PathVariable String sessionId) {
        return sessionHistoryService.deleteSession(sessionId)
                ? ResponseEntity.noContent().build()
                : ResponseEntity.notFound().build();
    }
}
