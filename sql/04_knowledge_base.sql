-- ============================================================================
-- 04_knowledge_base.sql
-- 说明：独立 RAG 知识库模块表结构（支持多知识库 + 文档状态机 + pgvector 1024 维 HNSW 索引）。
-- 前置条件：已执行 01_extensions.sql（启用 vector 扩展）。
-- 执行示例：psql -U postgres -d geoai -f sql/04_knowledge_base.sql
-- ============================================================================

-- 1. 知识库集合表（支持多个独立 RAG 库；description 同时作为给大模型看的使用说明/路由依据）
CREATE TABLE IF NOT EXISTS kb_collection (
    id          VARCHAR(64)  PRIMARY KEY,
    name        VARCHAR(128) NOT NULL,
    description TEXT         NOT NULL DEFAULT '',
    created_at  TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    updated_at  TIMESTAMPTZ  NOT NULL DEFAULT NOW()
);

-- 2. 文档表（记录来源、状态机 pending/ready/failed、切片数与向量模型，避免半截脏数据被检索）
CREATE TABLE IF NOT EXISTS kb_document (
    id              VARCHAR(64)  PRIMARY KEY,
    kb_id           VARCHAR(64)  NOT NULL REFERENCES kb_collection(id) ON DELETE CASCADE,
    title           VARCHAR(255) NOT NULL,
    source_type     VARCHAR(32)  NOT NULL DEFAULT 'text',
    status          VARCHAR(16)  NOT NULL DEFAULT 'ready'
                    CHECK (status IN ('pending', 'ready', 'failed')),
    error_message   TEXT,
    chunk_count     INT          NOT NULL DEFAULT 0,
    embedding_model VARCHAR(128),
    created_at      TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    updated_at      TIMESTAMPTZ  NOT NULL DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS idx_kb_document_kb_id
    ON kb_document (kb_id, created_at DESC);

-- 3. 切片与向量表（固定 1024 维，适配 BAAI/bge-m3；冗余 kb_id 便于在 LIMIT 前直接按库过滤）
CREATE TABLE IF NOT EXISTS kb_chunk (
    id          BIGSERIAL    PRIMARY KEY,
    kb_id       VARCHAR(64)  NOT NULL REFERENCES kb_collection(id) ON DELETE CASCADE,
    doc_id      VARCHAR(64)  NOT NULL REFERENCES kb_document(id) ON DELETE CASCADE,
    chunk_index INT          NOT NULL,
    heading     VARCHAR(255) NOT NULL DEFAULT '',
    content     TEXT         NOT NULL,
    embedding   vector(1024) NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_kb_chunk_kb_id
    ON kb_chunk (kb_id);

CREATE INDEX IF NOT EXISTS idx_kb_chunk_doc_id
    ON kb_chunk (doc_id, chunk_index);

-- HNSW 余弦距离索引（与查询中的 embedding <=> ?::vector 对应）
CREATE INDEX IF NOT EXISTS idx_kb_chunk_embedding_hnsw
    ON kb_chunk USING hnsw (embedding vector_cosine_ops);
