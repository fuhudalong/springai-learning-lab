package com.learning.ai.server.controller;

import com.learning.ai.core.scene.ScenePatch;
import com.learning.ai.host.session.SessionHistoryService;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 多会话管理、历史恢复与线性撤回接口（供前端「对话」Tab 调用）。
 */
@RestController
@RequestMapping("/api/sessions")
public class SessionController {

    private final SessionHistoryService sessionHistoryService;

    public SessionController(SessionHistoryService sessionHistoryService) {
        this.sessionHistoryService = sessionHistoryService;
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
    public ResponseEntity<SessionHistoryService.SessionDetailView> rollback(
            @PathVariable String sessionId,
            @RequestParam("seq") long targetSeq
    ) {
        SessionHistoryService.SessionDetailView detail = sessionHistoryService.rollbackToSeq(sessionId, targetSeq);
        return detail != null ? ResponseEntity.ok(detail) : ResponseEntity.notFound().build();
    }

    @PostMapping("/{sessionId}/scene-patch")
    public ResponseEntity<Void> applyUiScenePatch(
            @PathVariable String sessionId,
            @RequestBody ScenePatch patch
    ) {
        sessionHistoryService.recordUiScenePatch(sessionId, patch);
        return ResponseEntity.noContent().build();
    }

    @DeleteMapping("/{sessionId}")
    public ResponseEntity<Void> deleteSession(@PathVariable String sessionId) {
        return sessionHistoryService.deleteSession(sessionId)
                ? ResponseEntity.noContent().build()
                : ResponseEntity.notFound().build();
    }
}
