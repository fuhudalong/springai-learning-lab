-- ============================================================================
-- 02_memory_and_sessions.sql
-- 说明：纯通用多会话管理 + 追加式线性运行事件日志（单一上下文真相源，支持撤回与恢复）
-- 设计原则：全部幂等（IF NOT EXISTS），方便重复执行与容器化初始化。
-- ============================================================================

CREATE TABLE IF NOT EXISTS chat_session (
    session_id    VARCHAR(128) PRIMARY KEY,
    title         VARCHAR(255) NOT NULL DEFAULT '新对话',
    summary       TEXT,
    active_branch VARCHAR(64)  NOT NULL DEFAULT 'main',
    created_at    TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    updated_at    TIMESTAMPTZ  NOT NULL DEFAULT NOW()
);

CREATE TABLE IF NOT EXISTS agent_history (
    entry_id          VARCHAR(64)  PRIMARY KEY,
    session_id        VARCHAR(128) NOT NULL REFERENCES chat_session(session_id) ON DELETE CASCADE,
    run_id            VARCHAR(32),
    run_status        VARCHAR(24),
    branch_id         VARCHAR(64)  NOT NULL DEFAULT 'main',
    parent_entry_id   VARCHAR(64),
    seq               BIGINT       NOT NULL,
    event_type        VARCHAR(32)  NOT NULL, -- USER_MESSAGE / THINKING / TOOL_CALL / TOOL_RESULT / FINAL
    content           TEXT,
    payload_json      JSONB,
    deprecated        BOOLEAN      NOT NULL DEFAULT FALSE,
    deprecated_reason VARCHAR(255),
    created_at        TIMESTAMPTZ  NOT NULL DEFAULT NOW()
);

ALTER TABLE agent_history ADD COLUMN IF NOT EXISTS run_id VARCHAR(32);
ALTER TABLE agent_history ADD COLUMN IF NOT EXISTS run_status VARCHAR(24);

CREATE INDEX IF NOT EXISTS idx_agent_history_session_branch_seq
    ON agent_history (session_id, branch_id, seq);

CREATE INDEX IF NOT EXISTS idx_agent_history_parent
    ON agent_history (parent_entry_id);
