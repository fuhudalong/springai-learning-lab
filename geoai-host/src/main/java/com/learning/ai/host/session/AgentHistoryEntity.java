package com.learning.ai.host.session;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.OffsetDateTime;
import java.util.Map;

/**
 * agent_history 表的 JPA 实体（线性事件日志，对应 sql/02_memory_and_sessions.sql）。
 *
 * 当前阶段只走线性 seq（不做分支与逻辑作废，保留表列供后续扩展）。
 * 通过按 seq 升序重放所有 SCENE_PATCH 事件，即可 100% 确定性地重建任意时刻的 SceneState。
 */
@Entity
@Table(name = "agent_history")
public class AgentHistoryEntity {

    @Id
    @Column(name = "entry_id", length = 64, nullable = false)
    private String entryId;

    @Column(name = "session_id", length = 128, nullable = false)
    private String sessionId;

    @Column(name = "run_id", length = 32)
    private String runId;

    @Column(name = "run_status", length = 24)
    private String runStatus;

    @Column(name = "branch_id", length = 64, nullable = false)
    private String branchId = "main";

    @Column(name = "parent_entry_id", length = 64)
    private String parentEntryId;

    @Column(name = "seq", nullable = false)
    private long seq;

    @Column(name = "event_type", length = 32, nullable = false)
    private String eventType;

    @Column(name = "content", columnDefinition = "text")
    private String content;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "payload_json", columnDefinition = "jsonb")
    private Map<String, Object> payloadJson;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "map_state_json", columnDefinition = "jsonb")
    private Map<String, Object> mapStateJson;

    @Column(name = "deprecated", nullable = false)
    private boolean deprecated;

    @Column(name = "deprecated_reason", length = 255)
    private String deprecatedReason;

    @Column(name = "created_at", nullable = false)
    private OffsetDateTime createdAt;

    public String getEntryId() {
        return entryId;
    }

    public void setEntryId(String entryId) {
        this.entryId = entryId;
    }

    public String getSessionId() {
        return sessionId;
    }

    public void setSessionId(String sessionId) {
        this.sessionId = sessionId;
    }

    public String getRunId() {
        return runId;
    }

    public void setRunId(String runId) {
        this.runId = runId;
    }

    public String getRunStatus() {
        return runStatus;
    }

    public void setRunStatus(String runStatus) {
        this.runStatus = runStatus;
    }

    public String getBranchId() {
        return branchId;
    }

    public void setBranchId(String branchId) {
        this.branchId = branchId;
    }

    public String getParentEntryId() {
        return parentEntryId;
    }

    public void setParentEntryId(String parentEntryId) {
        this.parentEntryId = parentEntryId;
    }

    public long getSeq() {
        return seq;
    }

    public void setSeq(long seq) {
        this.seq = seq;
    }

    public String getEventType() {
        return eventType;
    }

    public void setEventType(String eventType) {
        this.eventType = eventType;
    }

    public String getContent() {
        return content;
    }

    public void setContent(String content) {
        this.content = content;
    }

    public Map<String, Object> getPayloadJson() {
        return payloadJson;
    }

    public void setPayloadJson(Map<String, Object> payloadJson) {
        this.payloadJson = payloadJson;
    }

    public Map<String, Object> getMapStateJson() {
        return mapStateJson;
    }

    public void setMapStateJson(Map<String, Object> mapStateJson) {
        this.mapStateJson = mapStateJson;
    }

    public boolean isDeprecated() {
        return deprecated;
    }

    public void setDeprecated(boolean deprecated) {
        this.deprecated = deprecated;
    }

    public String getDeprecatedReason() {
        return deprecatedReason;
    }

    public void setDeprecatedReason(String deprecatedReason) {
        this.deprecatedReason = deprecatedReason;
    }

    public OffsetDateTime getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(OffsetDateTime createdAt) {
        this.createdAt = createdAt;
    }
}
