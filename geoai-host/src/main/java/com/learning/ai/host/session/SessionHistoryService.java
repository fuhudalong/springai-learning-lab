package com.learning.ai.host.session;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.learning.ai.core.protocol.HistoryEntry;
import com.learning.ai.core.protocol.HistoryEventType;
import com.learning.ai.core.protocol.HistoryStore;
import com.learning.ai.core.protocol.RunStatus;
import com.learning.ai.core.scene.SceneNode;
import com.learning.ai.core.scene.ScenePatch;
import com.learning.ai.core.scene.SceneState;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 会话与线性事件日志服务（基于 Spring Data JPA + ScenePatch 事件溯源）。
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
            List<SceneNode> sceneNodes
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
     * 懒创建（Lazy Session Creation）：仅在用户真正发出第一条消息时才落库建会话。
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
     * 把 ScenePatch 作为标准 SCENE_PATCH 事件落库。
     */
    @Override
    @Transactional
    public long appendScenePatch(String sessionId, String runId, ScenePatch patch) {
        Map<String, Object> payload = objectMapper.convertValue(patch, new TypeReference<>() {});
        String opName = patch != null && patch.op() != null ? patch.op().name() : "PATCH";
        return appendEvent(sessionId, runId, RunStatus.RUNNING, HistoryEventType.SCENE_PATCH, opName, payload);
    }

    /**
     * 记录用户在前端图层面板直接发起的手动场景修改（如开关图层显隐、调透明度、删图层/清空），
     * 让刷新重放与大模型下一轮感知到的 SceneState 保持 100% 单一真相。
     */
    @Transactional
    public boolean recordUiScenePatch(String sessionId, ScenePatch patch) {
        if (sessionId == null || sessionId.isBlank() || patch == null || patch.op() == null) {
            return false;
        }
        ChatSessionEntity session = sessionRepository.findById(sessionId).orElse(null);
        if (session == null) {
            return false;
        }
        Map<String, Object> payload = objectMapper.convertValue(patch, new TypeReference<>() {});
        appendEvent(sessionId, "ui", RunStatus.COMPLETED, HistoryEventType.SCENE_PATCH, patch.op().name(), payload);
        session.setUpdatedAt(OffsetDateTime.now());
        sessionRepository.save(session);
        return true;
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
                        RunStatus.fromDbValue(e.getRunStatus()),
                        HistoryEventType.fromDbValue(e.getEventType()),
                        e.getContent(),
                        e.getPayloadJson()
                ))
                .toList();
    }

    /**
     * 重放指定会话的所有历史 SCENE_PATCH 事件，重建当前的 SceneState。
     */
    @Override
    public SceneState rebuildSceneState(String sessionId) {
        List<AgentHistoryEntity> entries = historyRepository.findBySessionIdOrderBySeqAsc(sessionId);
        return SceneState.replay(extractScenePatches(entries));
    }

    /**
     * 加载会话完整详情：会话信息 + 线性历史事件 + 供前端声明式同步三维地球的 sceneNodes 存档快照。
     */
    public SessionDetailView loadSessionDetail(String sessionId) {
        ChatSessionEntity session = sessionRepository.findById(sessionId).orElse(null);
        if (session == null) {
            return null;
        }
        List<AgentHistoryEntity> entries = historyRepository.findBySessionIdOrderBySeqAsc(sessionId);
        SceneState scene = SceneState.replay(extractScenePatches(entries));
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
        return new SessionDetailView(toSessionView(session), views, scene.snapshot());
    }

    /**
     * 线性撤回：删除 targetSeq 之后的所有事件，并重新计算 SceneState 与 sceneNodes 快照。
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

    private List<ScenePatch> extractScenePatches(List<AgentHistoryEntity> entries) {
        List<ScenePatch> patches = new ArrayList<>();
        for (AgentHistoryEntity e : entries) {
            if ("SCENE_PATCH".equals(e.getEventType()) && e.getPayloadJson() != null) {
                patches.add(objectMapper.convertValue(e.getPayloadJson(), ScenePatch.class));
            }
        }
        return patches;
    }

    private SessionView toSessionView(ChatSessionEntity e) {
        return new SessionView(e.getSessionId(), e.getTitle(), e.getCreatedAt(), e.getUpdatedAt());
    }
}
