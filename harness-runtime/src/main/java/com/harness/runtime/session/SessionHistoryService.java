package com.harness.runtime.session;

import com.harness.runtime.session.persistence.AgentHistoryEntity;
import com.harness.runtime.session.persistence.AgentHistoryRepository;
import com.harness.runtime.session.persistence.ChatSessionEntity;
import com.harness.runtime.session.persistence.ChatSessionRepository;

import com.harness.core.model.HistoryEntry;
import com.harness.core.model.HistoryEventType;
import com.harness.core.spi.ExecutionRuntime;
import com.harness.core.spi.HistoryStore;
import com.harness.core.model.RunStatus;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 纯通用会话与线性事件日志服务（基于 Spring Data JPA，零领域状态耦合）。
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
            List<HistoryEventView> events
    ) {
    }

    private final ChatSessionRepository sessionRepository;
    private final AgentHistoryRepository historyRepository;
    private final ObjectProvider<ExecutionRuntime> executionRuntimeProvider;

    public SessionHistoryService(
            ChatSessionRepository sessionRepository,
            AgentHistoryRepository historyRepository,
            ObjectProvider<ExecutionRuntime> executionRuntimeProvider
    ) {
        this.sessionRepository = sessionRepository;
        this.historyRepository = historyRepository;
        this.executionRuntimeProvider = executionRuntimeProvider;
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
                .filter(e -> e.eventType() != null)
                .toList();
    }

    /**
     * 加载会话完整详情：会话元信息 + 通用运行事件轨迹（自动忽略老库中残留的非通用事件类型）。
     */
    public SessionDetailView loadSessionDetail(String sessionId) {
        ChatSessionEntity session = sessionRepository.findById(sessionId).orElse(null);
        if (session == null) {
            return null;
        }
        List<HistoryEventView> views = historyRepository.findBySessionIdOrderBySeqAsc(sessionId).stream()
                .filter(e -> HistoryEventType.fromDbValue(e.getEventType()) != null)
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
        return new SessionDetailView(toSessionView(session), views);
    }

    /**
     * 线性撤回：删除 targetSeq 之后的所有事件。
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
        // 联动释放该会话关联的沙盒容器与宿主机工作区，避免孤儿容器堆积
        if (executionRuntimeProvider != null) {
            ExecutionRuntime rt = executionRuntimeProvider.getIfAvailable();
            if (rt != null) {
                rt.dropSession(sessionId, true);
            }
        }
        return true;
    }

    private SessionView toSessionView(ChatSessionEntity e) {
        return new SessionView(e.getSessionId(), e.getTitle(), e.getCreatedAt(), e.getUpdatedAt());
    }
}
