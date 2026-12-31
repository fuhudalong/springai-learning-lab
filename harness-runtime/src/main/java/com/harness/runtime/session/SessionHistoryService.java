package com.harness.runtime.session;

import com.harness.core.context.CompactionModels.CompactionOutcome;
import com.harness.core.context.CompactionModels.ContextUsageSnapshot;
import com.harness.core.context.CompactionPlanner;
import com.harness.runtime.context.ContextCompactor;
import com.harness.core.model.HistoryEntry;
import com.harness.core.model.HistoryEventType;
import com.harness.core.model.RunStatus;
import com.harness.core.spi.ExecutionRuntime;
import com.harness.core.spi.HistoryStore;
import com.harness.runtime.config.CompactionProperties;
import com.harness.runtime.diagnostics.TraceDiagnosticsAnalyzer;
import com.harness.runtime.diagnostics.TraceDiagnosticsModels.TraceDiagnosticsReport;
import com.harness.runtime.diagnostics.TraceReportExporter;
import com.harness.runtime.session.persistence.AgentHistoryEntity;
import com.harness.runtime.session.persistence.AgentHistoryRepository;
import com.harness.runtime.session.persistence.ChatSessionEntity;
import com.harness.runtime.session.persistence.ChatSessionRepository;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 纯通用会话与线性事件日志服务（基于 Spring Data JPA，零领域状态耦合，支持事件溯源压缩与无损撤回）。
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
            ContextUsageSnapshot contextUsage,
            TraceDiagnosticsReport traceDiagnostics
    ) {
    }

    public record CompactSessionResponse(
            CompactionOutcome outcome,
            SessionDetailView detail
    ) {
    }

    private final ChatSessionRepository sessionRepository;
    private final AgentHistoryRepository historyRepository;
    private final ObjectProvider<ExecutionRuntime> executionRuntimeProvider;
    private final ObjectProvider<CompactionPlanner> compactionPlannerProvider;
    private final ObjectProvider<ContextCompactor> contextCompactorProvider;
    private final ObjectProvider<CompactionProperties> compactionPropertiesProvider;

    public SessionHistoryService(
            ChatSessionRepository sessionRepository,
            AgentHistoryRepository historyRepository,
            ObjectProvider<ExecutionRuntime> executionRuntimeProvider,
            ObjectProvider<CompactionPlanner> compactionPlannerProvider,
            ObjectProvider<ContextCompactor> contextCompactorProvider,
            ObjectProvider<CompactionProperties> compactionPropertiesProvider
    ) {
        this.sessionRepository = sessionRepository;
        this.historyRepository = historyRepository;
        this.executionRuntimeProvider = executionRuntimeProvider;
        this.compactionPlannerProvider = compactionPlannerProvider;
        this.contextCompactorProvider = contextCompactorProvider;
        this.compactionPropertiesProvider = compactionPropertiesProvider;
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

    @Override
    @Transactional
    public void updateSummary(String sessionId, String summary) {
        sessionRepository.findById(sessionId).ifPresent(s -> {
            s.setSummary(summary);
            s.setUpdatedAt(OffsetDateTime.now());
            sessionRepository.save(s);
        });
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
     * 加载会话完整详情：会话元信息 + 通用运行事件轨迹 + 实时上下文 Token 水位快照。
     */
    public SessionDetailView loadSessionDetail(String sessionId) {
        ChatSessionEntity session = sessionRepository.findById(sessionId).orElse(null);
        if (session == null) {
            return null;
        }
        List<AgentHistoryEntity> rawEntities = historyRepository.findBySessionIdOrderBySeqAsc(sessionId);
        List<HistoryEventView> views = rawEntities.stream()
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
        List<HistoryEntry> entries = rawEntities.stream()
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

        CompactionPlanner planner = compactionPlannerProvider != null
                ? compactionPlannerProvider.getIfAvailable(CompactionPlanner::new)
                : new CompactionPlanner();
        CompactionProperties props = compactionPropertiesProvider != null
                ? compactionPropertiesProvider.getIfAvailable(CompactionProperties::new)
                : new CompactionProperties();
        ContextUsageSnapshot usage = planner.inspectUsage(entries, props.getTriggerTokens());
        TraceDiagnosticsReport diagnostics = TraceDiagnosticsAnalyzer.analyzeLatestRun(entries);
        return new SessionDetailView(toSessionView(session), views, usage, diagnostics);
    }

    /**
     * 导出指定会话最新一轮运行的诊断单（markdown）或回归用例夹具（json）。
     */
    public String exportLatestTrace(String sessionId, String format) {
        ChatSessionEntity session = sessionRepository.findById(sessionId).orElse(null);
        if (session == null) {
            return null;
        }
        List<HistoryEntry> entries = loadHistory(sessionId);
        if ("json".equalsIgnoreCase(format)) {
            return TraceReportExporter.exportJsonFixture(sessionId, session.getTitle(), entries);
        }
        return TraceReportExporter.exportMarkdown(sessionId, session.getTitle(), entries);
    }

    /**
     * 手动触发指定会话的上下文压缩（可自定义保留最近 N 轮完整对话）。
     */
    public CompactSessionResponse compactSession(String sessionId, Integer keepRecentTurns) {
        if (!sessionRepository.existsById(sessionId)) {
            return null;
        }
        ContextCompactor compactor = contextCompactorProvider != null ? contextCompactorProvider.getIfAvailable() : null;
        if (compactor == null) {
            return new CompactSessionResponse(
                    CompactionOutcome.skipped("manual", "上下文压缩器未装配", 0),
                    loadSessionDetail(sessionId)
            );
        }
        List<HistoryEntry> history = loadHistory(sessionId);
        CompactionPlanner planner = compactionPlannerProvider != null
                ? compactionPlannerProvider.getIfAvailable(CompactionPlanner::new)
                : new CompactionPlanner();
        CompactionProperties props = compactionPropertiesProvider != null
                ? compactionPropertiesProvider.getIfAvailable(CompactionProperties::new)
                : new CompactionProperties();
        int uncompacted = planner.inspectUsage(history, props.getTriggerTokens()).uncompactedTurns();
        int defaultKeep = Math.max(1, Math.min(2, uncompacted - 1));
        int safeKeep = keepRecentTurns != null ? Math.max(1, Math.min(keepRecentTurns, 10)) : defaultKeep;
        String runId = "cmp-" + UUID.randomUUID().toString().substring(0, 6);
        CompactionOutcome outcome = compactor.compactManually(sessionId, runId, history, safeKeep, null);
        return new CompactSessionResponse(outcome, loadSessionDetail(sessionId));
    }

    /**
     * 线性撤回：删除 targetSeq 之后的所有事件，并自动重新同步 chat_session.summary（撤回到压缩点前自动恢复无损历史）。
     */
    @Transactional
    public SessionDetailView rollbackToSeq(String sessionId, long targetSeq) {
        if (!sessionRepository.existsById(sessionId)) {
            return null;
        }
        historyRepository.deleteBySessionIdAndSeqGreaterThan(sessionId, targetSeq);
        List<HistoryEntry> remaining = loadHistory(sessionId);
        String latestSummary = null;
        for (HistoryEntry entry : remaining) {
            if (entry.eventType() == HistoryEventType.COMPACTION && entry.content() != null && !entry.content().isBlank()) {
                latestSummary = entry.content().trim();
            }
        }
        String finalSummary = latestSummary;
        sessionRepository.findById(sessionId).ifPresent(s -> {
            s.setSummary(finalSummary);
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
