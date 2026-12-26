-- ============================================================================
-- 01_extensions.sql
-- 说明：为 geoai 库启用 AI 向量检索 (pgvector) 与空间计算 (PostGIS) 扩展。
-- 前置条件：目标 PostgreSQL 实例需已安装对应扩展文件（DLL / SO）。
-- 执行示例：psql -U postgres -d geoai -f sql/01_extensions.sql
-- ============================================================================

-- 向量检索扩展（RAG vector_store 使用）
CREATE EXTENSION IF NOT EXISTS vector;

-- 空间数据扩展（GIS ST_DWithin / ST_AsMVT 使用）
CREATE EXTENSION IF NOT EXISTS postgis;
