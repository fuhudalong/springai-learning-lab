-- ============================================================================
-- 02_memory_and_sessions.sql
-- 说明：会话管理 + Git 式追加事件日志（单一历史真相源，支持恢复与地图时间倒流）
-- 注：原过渡期表 spring_ai_chat_memory 已随 ContextProjector 上线而废弃，新环境不再创建。
-- 设计原则：全部幂等（IF NOT EXISTS），方便 Dockerfile /docker-entrypoint-initdb.d/ 与 CI/CD 重复执行。
-- ============================================================================

-- 1. 多会话主表（管理侧边栏会话列表、标题、摘要与当前活跃分支）
CREATE TABLE IF NOT EXISTS chat_session (
    session_id    VARCHAR(128) PRIMARY KEY,
    title         VARCHAR(255) NOT NULL DEFAULT '新对话',
    summary       TEXT,
    active_branch VARCHAR(64)  NOT NULL DEFAULT 'main',
    created_at    TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    updated_at    TIMESTAMPTZ  NOT NULL DEFAULT NOW()
);

-- 3. Git 式追加事件日志表（借鉴 lingshuo ba HistoryStore + 关联 Cesium 地图快照实现“时间倒流”）
-- 设计亮点：
-- - 只追加不物理删除（审计完整）
-- - parent_entry_id + branch_id 支持从任意检查点分叉实验
-- - deprecated / deprecated_reason 支持逻辑作废，防止模型复用过期结论
-- - map_state_json 记录该节点的地图状态/动作快照，回溯时对话与地球同步倒流
CREATE TABLE IF NOT EXISTS agent_history (
    entry_id          VARCHAR(64)  PRIMARY KEY,
    session_id        VARCHAR(128) NOT NULL REFERENCES chat_session(session_id) ON DELETE CASCADE,
    run_id            VARCHAR(32),
    run_status        VARCHAR(24),
    branch_id         VARCHAR(64)  NOT NULL DEFAULT 'main',
    parent_entry_id   VARCHAR(64),
    seq               BIGINT       NOT NULL,
    event_type        VARCHAR(32)  NOT NULL, -- USER_MESSAGE / ASSISTANT_MESSAGE / TOOL_CALL / TOOL_RESULT / MAP_ACTION / FINAL
    content           TEXT,
    payload_json      JSONB,
    map_state_json    JSONB,
    deprecated        BOOLEAN      NOT NULL DEFAULT FALSE,
    deprecated_reason VARCHAR(255),
    created_at        TIMESTAMPTZ  NOT NULL DEFAULT NOW()
);

-- 幂等兼容已建旧表（补充 run_id / run_status 用于识别中途崩溃残留）
ALTER TABLE agent_history ADD COLUMN IF NOT EXISTS run_id VARCHAR(32);
ALTER TABLE agent_history ADD COLUMN IF NOT EXISTS run_status VARCHAR(24);

CREATE INDEX IF NOT EXISTS idx_agent_history_session_branch_seq
    ON agent_history (session_id, branch_id, seq);

CREATE INDEX IF NOT EXISTS idx_agent_history_parent
    ON agent_history (parent_entry_id);
