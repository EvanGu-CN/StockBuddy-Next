# StockBuddy-Next — AI Coding Agent 工程契约 (`AGENTS.md`)

> 本文件是 `StockBuddy-Next` 独立工程的全局红线契约。所有 AI Coding Agent 在执行任意开发任务前，必须先阅读本文件与根目录 `StockBuddy-Next-全新架构开发设计文档.md`。

---

## 1. 项目定位与绝对独立原则

- **彻底独立的新工程（Greenfield v2.0）**：`StockBuddy-Next` 是一个从零构建的独立全栈项目。**严禁在运行时或代码中引用、import、代理或连接任何老项目路径与老数据库**（禁止出现 `STOCKBUDDY_WEB_ROOT`、`../StockBuddy`、`stock_valuation`、`stockbuddy_hybrid`、8000 旧单体端口或老库冗余字段）。
- **唯一权威蓝图**：模块边界、表结构、API/Kafka/HMAC 协议与阶段任务以 `StockBuddy-Next-全新架构开发设计文档.md` 为准。
- **单轮单任务纪律**：每轮仅执行用户显式指定的单个任务编号（如 `A-03`、`B-02`）。严禁跨阶段抢跑、擅自修改无关模块或重写已确认契约。

---

## 2. 目录边界与技术栈锁定

| 目录 | 定位与强制技术栈 | 边界约束 |
| --- | --- | --- |
| `apps/web/` | **React 18 + TypeScript 5 + Vite + Tailwind + ECharts 前端工作台** | 仅通过 `/api/v2/*` 与 Java `core-api` 通信；严禁直连 Python `ai-engine` 或跨过网关 |
| `services/core-api/` | **Java 21 + Spring Boot 3.3 主业务中台（端口 `8081`）** | **强制锁定 JDK 21**（禁止降级 JDK 8）；承接全部对外 REST API + SSE、JWT 鉴权、限流、Singleflight、Outbox、Kafka、确定性金融计算与业务主库写入 |
| `services/ai-engine/` | **Python 3.12 纯 AI 能力微服务（端口 `8091`）** | 使用独立 `services/ai-engine/.venv`；仅负责行情/公告轻量采集、金融 RAG、LLM 推理、受控 Agent、Fernet 密钥加解密与 Eval；**禁止直写业务主表（仅写 `rag_*`、`ai_profiles` 密文及 `ai_eval_*`）** |
| `deploy/` | **基础设施与路由编排**（Docker Compose: Redis 7 + Kafka KRaft + Qdrant + Prometheus + Grafana + Nginx） | 严禁硬编码真实密码、API Key、JWT Secret 或 HMAC 密钥 |

---

## 3. 核心业务与金融防幻觉红线

1. **A/H 实体严格分离**：仅支持 A 股（`market='A_SHARE'`，`secid` 正则 `[012]\.\d{6}`，币种 `CNY`）与港股（`market='HK_STOCK'`，`secid` 正则 `116\.\d{5}`，币种 `HKD`）。缓存 Key、自选唯一约束、数据库查询、RAG 检索必须同时绑定 `(market, secid)`，严禁合并同一公司的 A/H 实体。
2. **严格 `user_id` 隔离**：所有私有业务（自选股、价格历史、估值批次、研报、积分账户、BYOK 配置）读写必须由 `UserContext` 注入当前登录 `user_id`；越权查询一律返回 `404` 或 `403`，管理员身份不构成越权查看他人私有自选/持仓数据的理由。
3. **1~5 档执行价格纪律**：
   - `stocks` 固定存储 `buy_price_1..5` 与 `sell_price_1..5`，用户独立配置启用档数 `1..5`（默认买 4 / 卖 3）；减少启用档数时仅让末端价格休眠，**严禁擦除末端历史价**。
   - `stock_price_history` 仅记录稳定配置变更，**严禁把动态行情（现价、PE、PB、涨跌幅）写入配置历史**。
4. **模型输出不可信 & 研究不自动改档**：
   - LLM 严禁输出买卖价格档位，严禁直接修改业务表。
   - 必须经过 Stage 1 联网/RAG 取证（无有效证据显式拒答 `EVIDENCE_INSUFFICIENT`）→ Stage 2 有界 JSON 转写（最多 2 次带错因修复，仍失败则降级保留原文 `PARTIAL_DEGRADED`）→ Java `ValuationContractValidator`（`BigDecimal` 复算加权现值与区间校验）→ `ReferenceLadderEngine`（`BigDecimal` Tick Grid 推导只读参考分档）。
   - 仅当用户显式调用 `POST /api/v2/valuations/apply` 时，才更新 `stocks` 有效档位并记入 `stock_price_history`。
5. **时间与精度口径**：
   - 面向用户时间统一 `Asia/Shanghai`；缺失数据返回 `null`，绝不补零或估算。
   - 价格、股息、加权现值、分档步长与比例一律使用 `BigDecimal`（Java）/`Decimal`（Python），严禁使用 `double`/`float` 做金额计算。
   - 模型输出 Markdown/HTML 必须经 OWASP HTML Sanitizer 转义清洗后才可入库或前端渲染。

---

## 4. 数据库、Kafka 与事务一致性规范

- **独立纯洁 Schema**：统一使用独立新建数据库 **`stockbuddy_v2`**，由 `services/core-api/src/main/resources/db/migration/` 下的 Flyway 脚本（`V1`~`V4`）全权管理建表与索引。
- **消息中间件锁定 Apache Kafka（KRaft）**：
  - 派发 Topic `stockbuddy.ai.task.dispatch`（6 分区，Key=`market:secid`）；回传 Topic `stockbuddy.ai.task.event`（6 分区，Key=`batchId` 保序）；死信 Topic `stockbuddy.ai.task.dlq`（3 分区）；
  - Java Producer 必须开启 `acks=all` 与 `enable.idempotence=true`，收到确认后同步将 `ai_task_items` 从 `PENDING` CAS 推进为 `DISPATCHED` 并记录 `dispatched_at`；
  - Java Consumer 使用 `AckMode.MANUAL_IMMEDIATE`；Python `aiokafka` 必须配置 `enable_auto_commit=False`、`max_poll_records=1`、`max_poll_interval_ms=600000`，仅在事件发布确认后提交 Offset。
- **原子事务与 Singleflight 回滚保护**：积分预扣（`SELECT ... FOR UPDATE`）、建单（`ai_batches` / `ai_task_items`）与写 `ai_outbox_events` 必须在同一个 MySQL 本地事务提交；已抢占的并发槽位与 Redis Singleflight Leader 锁必须注册事务回滚清理钩子。
- **绝对幂等退款**：退款通过 `ai_task_items.refunded` CAS 更新 + `ai_point_ledger.idempotency_key` 唯一键保证幂等，且退款后余额不超过 7 天周期额度上限；BYOK（`ai_source='BYOK'`）零扣费、零退款。
- **SQL 安全**：所有 SQL 必须参数化绑定，严禁拼接 SQL 字符串。

---

## 5. 跨服务通信与安全红线

- **明文 API Key 永不越界**：API Key 的 Fernet 加解密完全收口在 `services/ai-engine` 本机内存中（依赖 `AI_PROFILE_ENCRYPTION_KEY`）。Java `core-api`、Kafka 消息、日志与前端响应中**绝对禁止**出现明文 API Key、密码、JWT 私钥或 `.env` 内容；Java 仅展示脱敏 `key_hint`。
- **内部 HTTP HMAC 鉴权**：`services/ai-engine` 的 `/internal/v1/*` 接口必须校验 `X-Timestamp`（防重放 ≤ 30s）、`X-Signature`（`HMAC-SHA256`）、`X-Trace-Id` 与 `X-Deadline-Ms`。
- **缓存边界**：Redis 语义缓存与 Singleflight 仅缓存公共客观估值与行情，严禁缓存用户私有档位或持仓数据。

---

## 6. 编码、测试与验收纪律

- **真实有效测试**：禁止在单测中 Mock 掉被测核心类或核心算法以凑通过；涉及并发（Singleflight/积分扣减）、幂等退款、A/H 实体隔离、Tick 边界取整、未登录 `401` 与越权 `403/404`，必须有真实断言。
- **每轮必跑验收命令**：
  ```powershell
  # 1. Java 中台测试（显式切至 JDK 21）
  $env:JAVA_HOME = "C:\Users\guqifan\.jdks\jdk-21.0.13.1+2"
  $env:Path = "$env:JAVA_HOME\bin;$env:Path"
  mvn -f services/core-api/pom.xml test

  # 2. Python AI 服务测试（使用独立 .venv）
  $env:PYTHONPATH = "services/ai-engine"
  .\services\ai-engine\.venv\Scripts\python.exe -m pytest services/ai-engine/tests -v

  # 3. 前端类型检查与构建（Phase D）
  npm --prefix apps/web run typecheck
  npm --prefix apps/web run build

  # 4. 编排校验与补丁整洁度
  docker compose -f deploy/docker-compose.yml config -q
  git diff --check
  ```
- **禁止越权运维**：除非用户明确指令，禁止执行 `git push` 或 `force-push`。
