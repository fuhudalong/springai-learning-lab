-- ============================================================================
-- 03_llm_models.sql
-- 说明：模型路由与能力注册表（对应 com.learning.ai.llm，借鉴 ba/host/llm/）。
-- 安全约定：表里只存 api_key_env（环境变量 / application-local.yml 的占位符名），绝不存明文 API Key！
-- ============================================================================

CREATE TABLE IF NOT EXISTS model_endpoint (
    id                VARCHAR(64)  PRIMARY KEY,
    role              VARCHAR(16)  NOT NULL CHECK (role IN ('SMART', 'FAST', 'VISION', 'LOCAL', 'EMBEDDING')),
    provider          VARCHAR(32)  NOT NULL,
    display_name      VARCHAR(128) NOT NULL,
    base_url          VARCHAR(255) NOT NULL,
    completions_path  VARCHAR(128) NOT NULL DEFAULT '/v1/chat/completions',
    model_name        VARCHAR(128) NOT NULL,
    api_key_env       VARCHAR(64),
    api_key_cipher    TEXT,
    supports_thinking BOOLEAN      NOT NULL DEFAULT FALSE,
    supports_vision   BOOLEAN      NOT NULL DEFAULT FALSE,
    enabled           BOOLEAN      NOT NULL DEFAULT TRUE,
    is_default        BOOLEAN      NOT NULL DEFAULT FALSE,
    priority          INT          NOT NULL DEFAULT 100,
    updated_at        TIMESTAMPTZ  NOT NULL DEFAULT NOW()
);

-- 幂等兼容已建旧表（新增 AES-256-GCM 加密密钥列 + 放开 EMBEDDING 角色约束）
ALTER TABLE model_endpoint ADD COLUMN IF NOT EXISTS api_key_cipher TEXT;
ALTER TABLE model_endpoint DROP CONSTRAINT IF EXISTS model_endpoint_role_check;
ALTER TABLE model_endpoint ADD CONSTRAINT model_endpoint_role_check
    CHECK (role IN ('SMART', 'FAST', 'VISION', 'LOCAL', 'EMBEDDING'));

CREATE INDEX IF NOT EXISTS idx_model_endpoint_role_priority
    ON model_endpoint (role, enabled, is_default DESC, priority ASC);

-- 预置 5 个常用示例端点（幂等插入，重复执行不覆盖用户已改的配置）
INSERT INTO model_endpoint
    (id, role, provider, display_name, base_url, completions_path, model_name, api_key_env, supports_thinking, supports_vision, enabled, is_default, priority)
VALUES
    ('sf-deepseek-v3',  'SMART',  'siliconflow', 'SiliconFlow · DeepSeek-V3',   'https://api.siliconflow.cn',          '/v1/chat/completions', 'deepseek-ai/DeepSeek-V3',   'SILICONFLOW_API_KEY', FALSE, FALSE, TRUE, TRUE,  10),
    ('ds-chat',         'SMART',  'deepseek',    'DeepSeek 官方 · chat',        'https://api.deepseek.com',            '/v1/chat/completions', 'deepseek-chat',             'DEEPSEEK_API_KEY',    FALSE, FALSE, TRUE, FALSE, 20),
    ('glm-4-flash',     'FAST',   'glm',         '智谱 · GLM-4-Flash（快模型）', 'https://open.bigmodel.cn/api/paas/v4','/chat/completions',    'glm-4-flash',               'GLM_API_KEY',         FALSE, FALSE, TRUE, TRUE,  10),
    ('sf-qwen3-vl-32b', 'VISION', 'siliconflow', 'SiliconFlow · Qwen3-VL-32B',  'https://api.siliconflow.cn',          '/v1/chat/completions', 'Qwen/Qwen3-VL-32B-Instruct','SILICONFLOW_API_KEY', FALSE, TRUE,  TRUE, TRUE,  10),
    ('ollama-qwen3-8b', 'LOCAL',     'ollama',      '本地 Ollama · Qwen3 8B',      'http://localhost:11434',              '/v1/chat/completions', 'qwen3:8b',                  NULL,                  TRUE,  FALSE, TRUE, TRUE,  10),
    ('sf-bge-m3',       'EMBEDDING', 'siliconflow', 'SiliconFlow · BGE-M3 (向量)', 'https://api.siliconflow.cn',          '/v1/embeddings',       'BAAI/bge-m3',               'SILICONFLOW_API_KEY', FALSE, FALSE, TRUE, TRUE,  10)
ON CONFLICT (id) DO NOTHING;
