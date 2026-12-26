-- ============================================================================
-- 00_create_database.sql
-- 说明：仅用于本机/物理机首次手动创建业务数据库 geoai。
-- Docker 环境下通常通过环境变量 POSTGRES_DB=geoai 自动创建，CI/CD 可跳过此文件。
-- 执行示例：psql -U postgres -f sql/00_create_database.sql
-- ============================================================================

SELECT 'CREATE DATABASE geoai ENCODING ''UTF8'''
WHERE NOT EXISTS (SELECT FROM pg_database WHERE datname = 'geoai')
\gexec
