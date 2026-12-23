# Spring AI Learning Lab

一个专为 Java 开发者设计的 **Spring AI 渐进式学习实验室**，基于 **Spring Boot 3.5.10 + Spring AI 1.1.2 + Java 21**（也兼容 Java 17，修改 `pom.xml` 中的 `<java.version>` 即可）。

## 1. 快速启动

1. 配置环境变量（默认兼容 DeepSeek，也可换成 OpenAI / 通义千问 / 硅基流动 / 本地 Ollama）：
   ```powershell
   $env:OPENAI_API_KEY="你的真实API_KEY"
   $env:OPENAI_BASE_URL="https://api.deepseek.com"
   $env:OPENAI_MODEL="deepseek-chat"
   ```
2. 使用 IntelliJ IDEA 打开本目录并等待 Maven 依赖下载完成，或执行：
   ```powershell
   mvn spring-boot:run
   ```

## 2. 接口验证清单（按学习顺序）

1. **多轮对话（ChatClient + ChatMemory）**
   ```http
   POST http://localhost:8080/api/ai/chat
   Content-Type: application/json

   { "sessionId": "s1", "message": "记住我叫小明，我正在学 Spring AI" }
   ```
   紧接着再发一次（保持 `sessionId` 不变）：
   ```json
   { "sessionId": "s1", "message": "我叫什么名字？我在学什么？" }
   ```

2. **流式输出（SSE 打字机效果）**
   ```http
   POST http://localhost:8080/api/ai/chat/stream
   Content-Type: application/json

   { "sessionId": "s1", "message": "用 5 条要点解释什么是 RAG" }
   ```

3. **结构化输出（Structured Output）**
   ```http
   GET http://localhost:8080/api/ai/plan?topic=Spring%20AI%20RAG&level=Java%E5%90%8E%E7%AB%AF
   ```

4. **工具调用（Tool Calling）**
   ```http
   POST http://localhost:8080/api/ai/chat/tools
   Content-Type: application/json

   { "sessionId": "s2", "message": "现在几点了？另外帮我估算学 RAG 和 MCP 各要多久" }
   ```

## 3. 目录分层说明

- `config/`：`ChatClient`、`ChatMemory` 与 Advisor 拦截链统一装配
- `controller/`：HTTP 与 SSE 入口，不耦合模型调用细节
- `service/`：AI 业务编排层（Prompt 参数、记忆 ID、Tool 挂载）
- `model/`：请求 DTO 与结构化输出 Record
- `tool/`：给大模型调用的本地 Java 工具方法
- `rag/`：预留的 RAG（检索增强生成）扩展位

## 4. 后续延伸路线

1. **记忆持久化**：将 `InMemoryChatMemoryRepository` 替换为 Redis / MySQL / PostgreSQL (`JdbcChatMemoryRepository`)。
2. **RAG 知识库**：引入 `spring-ai-advisors-vector-store` + `spring-ai-tika-document-reader` + `SimpleVectorStore`（进阶换 PgVector / Milvus）。
3. **MCP 协议**：把 `DemoTools` 暴露为 MCP Server，或接入第三方 MCP Server（如文件系统、GitHub、数据库查询）。
4. **多 Agent / 工作流**：引入路由分类（意图识别 → 专业子 Prompt / 子 Tool 集合）、Evaluator-Optimizer 自检闭环。
5. **工程化治理**：Token 计量与限流、Prompt 版本管理（外置到 `resources/prompts/*.st`）、评估测试集（Evaluation）。
