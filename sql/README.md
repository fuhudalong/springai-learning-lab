# SQL 初始化与迁移目录（供本机、Docker、CI/CD 共用）

所有脚本按数字前缀顺序执行，且必须保持**幂等（可重复执行不报错）**：

| 文件 | 作用 | 本机执行 | Docker `/docker-entrypoint-initdb.d/` |
| --- | --- | --- | --- |
| `00_create_database.sql` | 创建 `geoai` 数据库 | ✅ 首次执行 | 跳过（用 `POSTGRES_DB=geoai`） |
| `01_extensions.sql` | 启用 `vector` (`pgvector`) 与 `postgis` | 安装扩展后执行 | ✅ 挂载后自动执行 |
| `02_memory_and_sessions.sql` | 创建 `spring_ai_chat_memory`、`chat_session`、`agent_history` | ✅ 执行 | ✅ 挂载后自动执行 |

## 本机执行示例（PostgreSQL 17）

```powershell
# 1. 创建 geoai 数据库
& "C:\Program Files\PostgreSQL\17\bin\psql.exe" -U postgres -f sql/00_create_database.sql

# 2. 创建记忆与会话表
& "C:\Program Files\PostgreSQL\17\bin\psql.exe" -U postgres -d geoai -f sql/02_memory_and_sessions.sql

# 3. 安装 pgvector / PostGIS 后启用扩展
& "C:\Program Files\PostgreSQL\17\bin\psql.exe" -U postgres -d geoai -f sql/01_extensions.sql
```
