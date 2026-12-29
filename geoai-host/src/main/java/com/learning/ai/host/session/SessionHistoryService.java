package com.learning.ai.host.session;

import com.learning.ai.core.protocol.HistoryEntry;
import com.learning.ai.core.protocol.HistoryEventType;
import com.learning.ai.core.protocol.HistoryStore;
import com.learning.ai.core.protocol.RunStatus;
import com.learning.ai.core.scene.SceneState;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.learning.ai.core.model.MapAction;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 会话与线性事件日志服务（对标 ba/host/sessions/，基于 Spring Data JPA + 事件溯源）。
 */
@Service
public class SessionHistoryService implements HistoryStore {

    public record SessionView(
            String sessionId,
            String title,
            OffsetDateTime createdAt,
            OffsetDateTime updatedAt
    ) {
    }

    public record HistoryEventView(
            String entryId,
            long seq,
            String runId,
            String eventType,
            String content,
            Map<String, Object> payload,
            OffsetDateTime createdAt
    ) {
    }

    public record SessionDetailView(
            SessionView session,
            List<HistoryEventView> events,
            List<MapAction> replayActions
    ) {
    }

    private final ChatSessionRepository sessionRepository;
    private final AgentHistoryRepository historyRepository;
    private final ObjectMapper objectMapper;

    public SessionHistoryService(
            ChatSessionRepository sessionRepository,
            AgentHistoryRepository historyRepository,
            ObjectMapper objectMapper
    ) {
        this.sessionRepository = sessionRepository;
        this.historyRepository = historyRepository;
        this.objectMapper = objectMapper;
    }

    public List<SessionView> listSessions() {
        return sessionRepository.findAllByOrderByUpdatedAtDesc().stream()
                .map(this::toSessionView)
                .toList();
    }

    /**
     * 懒创建（Lazy Session Creation）：仅在用户真正发出第一条消息时才落库建会话，
     * 避免点“新建对话”不说话在 chat_session 表里留下大量空“新对话”垃圾记录。
     * 如果是首次发消息且标题为默认“新对话”，自动取前 24 字作为会话标题。
     */
    @Transactional
    public void ensureSession(String sessionId, String firstUserMessage) {
        OffsetDateTime now = OffsetDateTime.now();
        ChatSessionEntity session = sessionRepository.findById(sessionId).orElseGet(() -> {
            ChatSessionEntity fresh = new ChatSessionEntity();
            fresh.setSessionId(sessionId);
            fresh.setTitle("新对话");
            fresh.setActiveBranch("main");
            fresh.setCreatedAt(now);
            fresh.setUpdatedAt(now);
            return fresh;
        });

        if ("新对话".equals(session.getTitle()) && firstUserMessage != null && !firstUserMessage.isBlank()) {
            String trimmed = firstUserMessage.trim();
            session.setTitle(trimmed.length() > 24 ? trimmed.substring(0, 24) + "…" : trimmed);
        }
        session.setUpdatedAt(now);
        sessionRepository.save(session);
    }

    /**
     * 向指定会话追加一条线性事件，返回分配到的严格递增 seq。
     */
    @Override
    @Transactional
    public long appendEvent(
            String sessionId,
            String runId,
            RunStatus runStatus,
            HistoryEventType eventType,
            String content,
            Map<String, Object> payload
    ) {
        long nextSeq = historyRepository.findMaxSeqBySessionId(sessionId) + 1;
        AgentHistoryEntity entry = new AgentHistoryEntity();
        entry.setEntryId("ev-" + UUID.randomUUID().toString().substring(0, 12));
        entry.setSessionId(sessionId);
        entry.setRunId(runId);
        entry.setRunStatus(runStatus != null ? runStatus.dbValue() : RunStatus.RUNNING.dbValue());
        entry.setBranchId("main");
        entry.setSeq(nextSeq);
        entry.setEventType(eventType != null ? eventType.name() : HistoryEventType.USER_MESSAGE.name());
        entry.setContent(content);
        entry.setPayloadJson(payload);
        entry.setDeprecated(false);
        entry.setCreatedAt(OffsetDateTime.now());
        historyRepository.save(entry);
        return nextSeq;
    }

    /**
     * 把 MapAction 作为标准 MAP_ACTION 事件落库。
     */
    @Override
    @Transactional
    public long appendMapAction(String sessionId, String runId, MapAction action) {
        Map<String, Object> payload = objectMapper.convertValue(action, new TypeReference<>() {});
        return appendEvent(sessionId, runId, RunStatus.RUNNING, HistoryEventType.MAP_ACTION, action.action(), payload);
    }

    /**
     * 按 seq 升序加载指定会话的历史事件，供 ContextProjector 投影上下文（单一真相源）。
     */
    @Override
    public List<HistoryEntry> loadHistory(String sessionId) {
        return historyRepository.findBySessionIdOrderBySeqAsc(sessionId).stream()
                .map(e -> new HistoryEntry(
                        e.getSeq(),
                        e.getRunId(),
                        HistoryEventType.fromDbValue(e.getEventType()),
                        e.getContent(),
                        e.getPayloadJson()
                ))
                .toList();
    }

    /**
     * 重放指定会话的所有历史 MAP_ACTION 事件，重建当前的 SceneState。
     */
    @Override
    public SceneState rebuildSceneState(String sessionId) {
        List<AgentHistoryEntity> entries = historyRepository.findBySessionIdOrderBySeqAsc(sessionId);
        return SceneState.replay(extractMapActions(entries));
    }

    /**
     * 加载会话完整详情：会话信息 + 线性历史事件 + 供前端 Cesium 重建地球的 replayActions。
     */
    public SessionDetailView loadSessionDetail(String sessionId) {
        ChatSessionEntity session = sessionRepository.findById(sessionId).orElse(null);
        if (session == null) {
            return null;
        }
        List<AgentHistoryEntity> entries = historyRepository.findBySessionIdOrderBySeqAsc(sessionId);
        SceneState scene = SceneState.replay(extractMapActions(entries));
        List<HistoryEventView> views = entries.stream()
                .map(e -> new HistoryEventView(
                        e.getEntryId(),
                        e.getSeq(),
                        e.getRunId(),
                        e.getEventType(),
                        e.getContent(),
                        e.getPayloadJson(),
                        e.getCreatedAt()
                ))
                .toList();
        return new SessionDetailView(toSessionView(session), views, scene.toReplayActions());
    }

    /**
     * 线性撤回：删除 targetSeq 之后的所有事件，并重新计算 SceneState 与 replayActions。
     */
    @Transactional
    public SessionDetailView rollbackToSeq(String sessionId, long targetSeq) {
        if (!sessionRepository.existsById(sessionId)) {
            return null;
        }
        historyRepository.deleteBySessionIdAndSeqGreaterThan(sessionId, targetSeq);
        sessionRepository.findById(sessionId).ifPresent(s -> {
            s.setUpdatedAt(OffsetDateTime.now());
            sessionRepository.save(s);
        });
        return loadSessionDetail(sessionId);
    }

    @Transactional
    public boolean deleteSession(String sessionId) {
        if (!sessionRepository.existsById(sessionId)) {
            return false;
        }
        sessionRepository.deleteById(sessionId);
        return true;
    }

    private List<MapAction> extractMapActions(List<AgentHistoryEntity> entries) {
        List<MapAction> actions = new ArrayList<>();
        for (AgentHistoryEntity e : entries) {
            if ("MAP_ACTION".equals(e.getEventType()) && e.getPayloadJson() != null) {
                MapAction action = objectMapper.convertValue(e.getPayloadJson(), MapAction.class);
                actions.add(action);
            }
        }
        return actions;
    }

    private SessionView toSessionView(ChatSessionEntity e) {
        return new SessionView(e.getSessionId(), e.getTitle(), e.getCreatedAt(), e.getUpdatedAt());
    }
}
