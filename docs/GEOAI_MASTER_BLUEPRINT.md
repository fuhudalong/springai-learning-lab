# 《GeoAI 三维空间智能指挥台》详细技术蓝图与 8 周施工手册

> **协作模式升级（按你的真实习惯定制）**：  
> - **核心代码我来写**：每次只增量改 1 个小模块，拒绝黑盒大重构，每段代码都附“为什么要这样写”的中文注释；  
> - **你负责“看懂 + 抓包验证 + 复现/设计”**：每个模块配好**底层数据流图 + F12/日志/SQL 观察点 + 1 个 10 分钟独立微调题**，保证脱离 AI 你也能讲透原理、自己排查报错、自己设计同类系统。

---

## 一、你的硬件与模型资源最优架构（4060 笔记本 + 5070 Ti 台式机 + DS/GLM）

你的硬件配置在学习企业级 AI 工程时非常有优势，刚好可以模拟真实生产里的 **“云端模型 + 内网独立 GPU 推理节点 + 业务服务端分离”** 架构：

```mermaid
flowchart TB
    subgraph Laptop["笔记本（日常开发 · RTX 4060 8GB）"]
        FE["Vue3 + Cesium 前端<br/>localhost:5173"]
        BE["Spring Boot + Spring AI 后端<br/>localhost:8080"]
        DB["Docker: PostgreSQL 16<br/>(PostGIS + PgVector + ChatMemory)"]
        OLL_L["本地轻量 Ollama<br/>bge-m3(向量) / qwen3:8b 或 qwen3.5:9b"]
    end

    subgraph Cloud["云端 API（日常开发/高质量推理）"]
        DS["DeepSeek API<br/>deepseek-chat"]
        GLM["智谱 GLM API<br/>glm-4-flash / glm-4-plus"]
    end

    subgraph Desktop["台式机（远程/局域网 GPU 推理节点 · RTX 5070 Ti 16GB）"]
        OLL_R["远程 Ollama 服务<br/>OLLAMA_HOST=0.0.0.0:11434<br/>qwen3:14b / qwen3.5:9b(大上下文+多模态)"]
    end

    FE --> BE
    BE --> DB
    BE -- "Profile: deepseek / glm" --> Cloud
    BE -- "Profile: ollama-local" --> OLL_L
    BE -- "Profile: ollama-remote (局域网/Tailscale)" --> OLL_R
```

### 1. 多模型切换配置与真实避坑（非常重要！）

Spring AI 的 OpenAI Starter 默认会把请求路径拼成 `{base-url}/v1/chat/completions`。**DeepSeek、智谱 GLM、Ollama 的路径规则略有差异**，直接配错就会 404——提前看懂这一层 HTTP 路径拼接，你就能排查 90% 的模型接入报错：

| 供应商 | `base-url` | `completions-path` | 推荐测试模型 | 特点与用途 |
| :--- | :--- | :--- | :--- | :--- |
| **DeepSeek** | `https://api.deepseek.com` | `/v1/chat/completions`（默认即可） | `deepseek-chat` | 便宜、中文与 JSON 结构化极稳，**主力开发首选** |
| **智谱 GLM** | `https://open.bigmodel.cn/api/paas/v4` | **`/chat/completions`（必改！否则拼出 `/v4/v1/...` 报 404）** | `glm-4-flash`（免费/极低价）或 `glm-4-plus` | 非常适合高频联调测试、Tool Calling 表现不错 |
| **本地 Ollama (4060 8GB)** | `http://localhost:11434` | `/v1/chat/completions`（Ollama 兼容 OpenAI） | `qwen3:8b` 或 `qwen3.5:9b` + `bge-m3` | 断网调试首选；`qwen3.5:9b` 还自带原生多模态（能看遥感/地图截图） |
| **远程 Ollama (5070 Ti 16GB)** | `http://<台式机IP>:11434` | `/v1/chat/completions` | `qwen3:14b`（推荐主力）或 `qwen3.5:9b`（高量化+长上下文） | **14B 的中文 Tool Calling 和结构化 JSON 稳得多**；也可尝试 `30b-a3b / 35b-a3b`（MoE 混合卸载） |

> [!TIP]
> **面试加分点**：这套“笔记本跑业务 + 5070 Ti 跑远程推理节点（用局域网或 Tailscale 打通）+ Spring Profile 一键切云端/离线”的设计，在面试里可以直接包装成 **“云边混合 / 涉密内网私有化模型路由架构”**。

---

## 二、贯穿全项目的 5 条底层数据交互全景（看懂这 5 张流程，代码再长也不迷糊）

你在读任何前后端代码时，都只需要对照下面 5 条数据管道，看数据**从哪里来、变成了什么格式、传给了谁**：

### 管道 1：普通对话 & SSE 流式对话（第 1 周）
- **请求**：浏览器 `POST /api/ai/chat/stream`（JSON `{sessionId, message}`）
- **代理**：Vite 收到 `/api/...` → 原样转发给 `http://localhost:8080/api/...`（解决浏览器同源策略 CORS）
- **拦截链**：`MessageChatMemoryAdvisor` 按 `sessionId` 从内存/库取历史消息 → 拼成 `[system, user1, assistant1, ..., userN]` → 发给大模型 HTTP 接口（`stream: true`）
- **响应**：大模型吐出一个个 token 块 → Spring MVC 以 `Content-Type: text/event-stream` 不断 flush 到前端 → 前端 `ReadableStream` 逐段追加到 `messages.value[last].text`，Vue 响应式自动刷新界面。

### 管道 2：自然语言驱动 Cesium 地球（第 2 周）
- **关键原理**：大模型**绝对不直接写前端 JS 代码**，而是输出受控的 **JSON 指令契约**（`MapAction`）。
- **数据流**：
  `用户输入中文` → Spring AI 自动把 `MapAction.java` 的字段结构转成 JSON Schema 拼进 Prompt → 模型返回纯 JSON → Spring AI 反序列化成 Java `MapAction` → 返回给前端 → `cesiumViewer.ts` 的 `switch (action.action)` 执行对应 Cesium API（`Cartesian3.fromDegrees(lng, lat, height)`）。
- **反向交互（点地球问 AI）**：
  鼠标点 Canvas 屏幕像素 `(x, y)` → `viewer.camera.pickEllipsoid()` 得笛卡尔 `Cartesian3` → `Cartographic.fromCartesian()` 转弧度 → `Cesium.Math.toDegrees()` 转成人类可读的 `(lng, lat)` → 填入输入框发给后端。

### 管道 3：Tool Calling + PostGIS 空间查数（第 3 周）
**这是整个项目最核心的后端交互**——大模型不会直接连数据库，而是走 **2 轮 HTTP 往返**（Spring AI 在底层帮你自动闭环）：

```mermaid
sequenceDiagram
    participant U as 前端/用户
    participant S as Spring AI (ChatClient)
    participant L as 大模型 (DS/GLM/Ollama)
    participant T as Java @Tool (GeoQueryTools)
    participant PG as PostGIS 数据库

    U->>S: "查二七塔5公里内的变电站"
    S->>L: 第1轮请求：user消息 + 可用Tool清单(JSON Schema)
    L-->>S: 返回 tool_calls: findFacilitiesNearby(lng=113.66, lat=34.75, radiusMeters=5000)
    S->>T: 反射调用本地 Java 方法
    T->>PG: 参数化执行 ST_DWithin(geom::geography, ..., 5000)
    PG-->>T: 返回真实数据库行（含精确坐标与属性）
    T-->>S: 返回 JSON 字符串结果
    S->>L: 第2轮请求：带上 role="tool" 的真实查询结果
    L-->>S: 返回最终人话总结 + 结构化 GeoJSON/Action
    S-->>U: 前端显示文字答案 + Cesium 画5公里蓝圈并标点
```

> [!IMPORTANT]
> **为什么面试官最爱问这条链路？**  
> 因为它用 **Java 强类型参数 + PostGIS 参数化查询**，彻底解决了直接让大模型生成 SQL 的两大死穴：**SQL 注入风险** 和 **经纬度/空间函数幻觉**。

### 管道 4：RAG 行业文档溯源问答（第 4 周）
- **离线入库流**：`PDF/Markdown` → `TikaDocumentReader` 提取纯文本 → `TokenTextSplitter` 切分成 400–600 token 的块（保留 80 token 重叠防语义截断）→ `EmbeddingModel`（本地 `bge-m3` 或云端）转成 1024 维向量 → 存入 PostgreSQL 的 `vector_store` 表（带上 `metadata: {filename, page}`）。
- **在线问答流**：用户提问 → 问题转向量 → PostgreSQL 用余弦距离 `<=>` 查 Top-K 最相似片段 → `QuestionAnswerAdvisor` 把片段拼到 Prompt 中并要求“仅根据参考片段回答，必须注明出处文件名与页码” → 大模型生成带溯源回答。

### 管道 5：MVT 矢量切片 + AI 动态过滤（第 5 周）
- **底层瓦片流**：Cesium/矢量图层按视野请求 `/api/tiles/{z}/{x}/{y}.pbf` → Java 后端调 PostGIS `ST_AsMVT(q, 'layer_name')`（配合 `ST_TileEnvelope(z, x, y)` + `GiST` 索引 + 按缩放层级 `z` 动态抽稀）→ 返回二进制 PBF 切片。
- **AI 控制流**：用户说“只看 220kV 且负载超 80% 的站点” → AI 不去查几万条明细，而是返回一个 `FilterSpec` JSON（`{voltage: 220, minLoad: 0.8}`）+ 调用统计 `@Tool` 算出汇总数字 → 前端用该过滤条件高亮/刷新图层。

---

## 三、一体化数据库设计（1 个 PostgreSQL 容器搞定空间 + 向量 + 记忆）

为了最小化你的运维心智负担，整个项目只用 **1 个 PostgreSQL 16 实例**，同时装好 `postgis` 和 `pgvector` 两个插件（第 3 周我们会用一个 4 行 `Dockerfile` + `docker-compose.yml` 一键拉起）：

### 1. 业务空间表（第 3 & 5 周用）
```sql
CREATE EXTENSION IF NOT EXISTS postgis;
CREATE EXTENSION IF NOT EXISTS vector;

CREATE TABLE geo_facility (
    id          BIGSERIAL PRIMARY KEY,
    name        VARCHAR(128) NOT NULL,
    category    VARCHAR(64)  NOT NULL, -- 如: substation(变电站), tower(铁塔), sensor(监测点)
    voltage_kv  INT,                   -- 业务属性示例：电压等级
    load_rate   DOUBLE PRECISION,      -- 业务属性示例：负载率 0~1
    city        VARCHAR(64),
    geom        GEOMETRY(Point, 4326) NOT NULL, -- WGS84 经纬度点
    created_at  TIMESTAMP DEFAULT NOW()
);

-- 必建空间索引（面试必问：不建 GiST 索引，ST_DWithin 和 MVT 会全表扫描！）
CREATE INDEX idx_geo_facility_geom ON geo_facility USING GIST (geom);
CREATE INDEX idx_geo_facility_category ON geo_facility (category);
```

### 2. RAG 向量表（第 4 周由 Spring AI 自动建表或手动建）
- 表名 `vector_store`，核心列：`id (uuid)`、`content (text)`、`metadata (jsonb)`、`embedding (vector(1024))`，配 `HNSW` 向量索引。

### 3. 对话记忆表（第 4 周由 `JdbcChatMemoryRepository` 使用）
- 表名 `spring_ai_chat_memory`，核心列：`conversation_id`、`content`、`type (USER/ASSISTANT/SYSTEM/TOOL)`、`timestamp`。

---

## 四、8 周分步施工清单（含“能复现 + 能设计”验收标准）

每周你只需在对话里发对应的 **“开干口令”**，我就按本蓝图带你做完这一周：

| 周次 | 主题 | 我要交付的代码模块 | 你必须看懂/抓包验证的点 | 10 分钟独立复现/设计检验 |
| :--- | :--- | :--- | :--- | :--- |
| **W1** | `/chat`、SSE 流式、DS/GLM 多配置、前端破冰 | `application-{deepseek,glm}.yml`、前端 SSE 打字机接入 | 看懂 `SimpleLoggerAdvisor` 打印的 `messages` 历史拼接；F12 看 `text/event-stream` 数据帧与 Vite 代理 | 自己把配置文件从 DeepSeek 切到 GLM；口述一次 `/chat` 经过的 5 个类 |
| **W2** | 结构化输出 + Cesium 飞跃/打点/画线/点击拾取 | 扩展 `MapAction` 支持 `DRAW_LINE` + Cesium `ScreenSpaceEventHandler` 点击取经纬度 | F12 看后端吐出的纯 JSON 结构；打断点看 `Cartesian2 → Cartesian3 → Cartographic` 转换后的数值 | 不看答案，自己把画线颜色/线宽改掉，并新增 1 个“飞往郑州”的按钮 |
| **W3** | Docker PostGIS + `@Tool` 空间查数与缓冲区可视化 | `docker-compose.yml`、初始化模拟数据脚本、`GeoQueryTools.java`、前端画圆/标批量点 | 看控制台打印的 **2 轮大模型调用日志**（tool_call → tool_result）；跑 `EXPLAIN ANALYZE` 确认走了 `GiST` 索引 | 自己设计第 2 个 `@Tool` 的方法签名与入参描述（比如“按城市和类别统计设施数量”） |
| **W4** | PgVector RAG 知识库 + 对话记忆入库 PG | `RagIngestService.java`（文档切片入库）、`QuestionAnswerAdvisor` 挂载、`JdbcChatMemoryRepository` | 用数据库客户端看 `vector_store` 切出来的 chunk 与 metadata；对比不同 `topK` 与阈值对答案的影响 | 自己上传一份新 Markdown 笔记并验证能否带出处回答；能讲清 RAG 召回不准时的 3 个排查方向 |
| **W5** | MVT 矢量切片接口 + AI 动态过滤联动 | `MvtTileController.java`（`ST_AsMVT` + 缓存）、前端矢量加载与 AI 过滤样式联动 | 对比“GeoJSON 全量拉取”和“MVT 按层级切片”的 Network 体积与耗时（毫秒） | 画 1 张 5 层数据上图架构图（DB 索引 → 切片 → 缓存 → 传输 → 前端渲染），顺手彻底攻克老项目面试痛点 |
| **W6** | 4060 本地 & 5070 Ti 远程 Ollama + MCP Server | `application-ollama.yml`、远程 Ollama 连通测试、`GeoMcpServer` 暴露 PostGIS 工具 | 拔掉外网验证全离线跑通；在 Cursor/本地客户端直接连上你自己写的 MCP Server 查 PostGIS | 能独立讲清：为什么政企离线选 Ollama、7B vs 14B 显存怎么算、MCP 和 `@Tool` 的区别 |
| **W7** | 工程治理（Prompt 外置、自定义 Token/耗时 Advisor、限流降级） | `prompts/*.st` 模板、`MetricsAdvisor.java`、全局统一异常与降级兜底 | 看自定义 Advisor 拦截前后打印的 `usage.totalTokens` 和响应耗时 | 把整个项目画成 1 张清晰的系统架构图，录一段 2 分钟实操演示视频 |
| **W8** | 简历整合 + 高频深挖面试演练 | 更新后的简历项目文案（融入现有 2027 简历）+ 15 道直击你项目的深挖题库 | 针对“为什么用 Tool 不用裸 Text-to-SQL / 如何防幻觉 / 如何离线部署 / 前端如何解耦”逐一过关 | 不看笔记，流畅用 3 分钟讲完《GeoAI 三维空间智能指挥台》的设计动机、架构与踩坑 |

---

## 四（补充）、Vue 3 全栈渐进式扩充路线（从 1 个 `App.vue` 长成企业级前端）

你现在的 `D:\工程\geoai-cesium-web` 故意只写了 **1 个 `App.vue`**（零路由、零 Pinia、零组件库），就是为了让你**“从一个最薄的底子，按真实业务痛点每周只长出 1 个新概念”**，绝不被上来就 50 个文件的脚手架吓懵：

| 周次 | 业务驱动痛点（为什么这周必须学它？） | 引入的 Vue 3 核心概念 | `geoai-cesium-web` 实际扩充动作 |
| :--- | :--- | :--- | :--- |
| **W1** | 先让页面能动起来、数据变页面自动变 | SFC 三段式（`<script setup>` / `<template>` / `<style scoped>`）、`ref()`、`v-model`、`v-for`、`v-if`、`@click`、`onMounted / onBeforeUnmount` | 精读现有的 `App.vue`，理解为何 `Cesium.Viewer` 不进 `ref()`；自己动手加一个“飞往郑州”快捷按钮 |
| **W2** | `App.vue` 超过 250 行太乱了，聊天和地图搅在一起 | **组件拆分**：`defineProps`（父传子）、`defineEmits`（子传父）、`computed()`（计算属性） | 把 `App.vue` 拆成 3 个组件：`StatusHeader.vue`、`ChatPanel.vue`、`MapView.vue`（点地球后 `emit('pick-coord')` 回传经纬度） |
| **W3** | 多个组件都要操作地图/聊天，逻辑复制太丑 | **组合式函数（`composables/`）**、`watch()` + `nextTick()`（DOM 更新后自动滚到底部） | 抽离 `composables/useCesiumMap.ts` 和 `composables/useGeoChat.ts`；用 `watch + nextTick` 实现消息自动滚底 |
| **W4** | 要做 RAG 文档上传、列表管理和引用溯源抽屉 | **插槽（`slot`）**、`FormData` 文件上传、条件抽屉/弹窗、按需引入 UI 组件（如 Element Plus） | 封装通用 `BaseDrawer.vue`（用 `slot` 传内容），实现 PDF/MD 上传与“点击回答引用高亮原文” |
| **W5** | 聊天框、图层开关、右下角统计 3 个平级组件都要共享状态，`props/emit` 传三层太痛苦 | **Pinia 全局状态管理**（`defineStore`、`state / getters / actions`） | 引入 Pinia，仿照 `blade-gis` 建 2 个领域 Store：`stores/useMapStore.ts`（图层/过滤/选中要素）和 `stores/useChatStore.ts` |
| **W6** | 指挥台、RAG 知识库、模型/MCP 监控塞在一个页面装不下了 | **Vue Router 多页面路由**（`RouterView`、`RouterLink`、路由表）+ `.env` 环境变量 | 拆成 3 个标准页面：`pages/MapWorkbench.vue`（`/map`）、`pages/KnowledgeBase.vue`（`/kb`）、`pages/ModelSettings.vue`（`/settings`） |
| **W7** | 要正式打包上线，不再依赖 `pnpm dev` | `pnpm build` 产物原理 + **Nginx 托管 `dist/` 与 `try_files`（解决 History 路由刷新 404）** | 把前端打包交给 Docker Nginx 托管，Nginx 统一反向代理 `/api` 到 Spring Boot 8080，完成真全栈部署闭环 |

> [!TIP]
> **学完这 7 周，你就真正通关了企业级 Vue 3 全栈**：  
> 以后打开公司任何几万行的 Vue 3 大项目，你一眼就能认出里面的 **`pages/`（路由页）→ `components/`（拆分的组件）→ `composables/`（复用逻辑）→ `stores/`（Pinia 全局状态）→ `api/`（接口层）→ `types/`（契约层）**，再也不会“除了让 AI 改，自己完全看不懂”。

---

## 五、下一次新对话 / 额度刷新后直接复制的“开干口令”

为了让你以后新开对话不用重新解释背景、不浪费 Token，直接按进度复制下面任意一句给我即可：

- **启动第 1 周**：
  > 请读取 `D:\工程\springai-learning-lab\docs\GEOAI_MASTER_BLUEPRINT.md`，我们正式开始 **W1**：先帮我加上 DeepSeek 和 GLM 的 Spring Profile 配置，再把前端 `App.vue` 改造成支持 `/api/ai/chat/stream` 流式打字机，并一步步带我用 F12 和后端日志看懂底层数据交互。
- **启动第 2 周**：
  > 请读取 `D:\工程\springai-learning-lab\docs\GEOAI_MASTER_BLUEPRINT.md`，开始 **W2**：扩展 `MapAction` 支持画线（`DRAW_LINE`），并在 `cesiumViewer.ts` 加上鼠标点击地球获取经纬度，讲清楚坐标转换原理。
- **启动第 3 周**：
  > 请读取 `D:\工程\springai-learning-lab\docs\GEOAI_MASTER_BLUEPRINT.md`，开始 **W3**：帮我写 Docker 的 `PostGIS + PgVector` 一体化编排文件、模拟数据导入脚本，以及基于 `@Tool` 的附近设施空间查询和前端缓冲区画圈。
- **启动第 4 周**：
  > 请读取 `D:\工程\springai-learning-lab\docs\GEOAI_MASTER_BLUEPRINT.md`，开始 **W4**：把 `PgVector` RAG 知识库和 `JdbcChatMemoryRepository` 持久化记忆接进来，带我看清文档切片、向量检索和溯源提示词。
- **启动第 5 周**：
  > 请读取 `D:\工程\springai-learning-lab\docs\GEOAI_MASTER_BLUEPRINT.md`，开始 **W5**：实现基于 `ST_AsMVT` 的矢量切片接口，并与 AI 动态过滤高亮联动。
- **启动第 6 周**：
  > 请读取 `D:\工程\springai-learning-lab\docs\GEOAI_MASTER_BLUEPRINT.md`，开始 **W6**：帮我配置笔记本 4060 / 台式机 5070 Ti 远程 Ollama 离线接入，并把 PostGIS 查询工具改造成标准 MCP Server。
- **启动第 7 周**：
  > 请读取 `D:\工程\springai-learning-lab\docs\GEOAI_MASTER_BLUEPRINT.md`，开始 **W7**：把 Prompt 外置到 `.st` 文件，写自定义 Token/耗时统计 `Advisor`，并帮我梳理终极架构图和 2 分钟演示脚本。
