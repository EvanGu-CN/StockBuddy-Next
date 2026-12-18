# StockBuddy-Next 全新纯正架构开发设计文档（v2.0 独立重构版）

> **文档定位**：以老项目 `EvanGu-CN/StockBuddy-Community`（`d:\AICodingProjects\StockBuddy`）为**领域需求与金融规则参考蓝本**，**彻底脱离老项目运行时、老代码与老数据库**，从零构建一套**完全独立、纯正现代、代码边界极其干净**的「Java 主业务中台 + Python 纯 AI 能力服务 + React TS 前端」工程系统。
> **安全边界**：老项目目录与老项目数据库保持 **100% 只读不动**；新项目放置在全新独立仓库 `StockBuddy-Next/`，支持一键启动、独立部署，便于长期演进与二次开发。

---

## 第 1 章：为什么从“混合兼容”升级为“全新独立重构”

### 1.1 老项目混合挂载模式 vs 全新独立重构模式

| 对比维度 | 混合挂载模式（v1.x 绞杀者过渡） | 全新独立重构模式（v2.0 `StockBuddy-Next`） |
| --- | --- | --- |
| **运行时独立性** | 需同时起老 Python 单体（`8000`）+ 新 Java（`8081`）+ 新 Worker（`8091`） | **彻底砍掉老单体 `8000`**，全站只有 **Frontend + Java Core API + Python AI Engine** |
| **代码耦合度** | Worker 需通过 `STOCKBUDDY_WEB_ROOT` 只读 import 老 `web/` | **零外部路径依赖**，Python AI 服务完全自主、干净、可独立容器化打包 |
| **数据库纯洁度** | 被迫兼容 `web/db.py` 12 张老表冗余列（如 `last_grant_slot`、负 `stock_id` 等） | **全新 Schema `stockbuddy_v2`**，规范枚举、外键/索引清晰、无历史包袱 |
| **前端技术栈** | 复用老项目 `650KB` 原生无框架 `app.js` + 31 个碎片 JS | **React 18 + TypeScript + Vite + Tailwind/Ant Design + ECharts**，强类型 OpenAPI 契约 |
| **架构清晰度** | 需维护 8000 老单体和历史兼容字段 | **100% 现代企业级微服务架构**：前后端分离、控制面/AI面彻底解耦、职责边界清晰 |

### 1.2 范围取舍策略（聚焦核心投研闭环，裁剪边缘重资产）

老项目 `StockBuddy/web` 共有 165+ 个接口（含 38 个业务模块），其中大量属于重运营和行情爬虫杂项。**`StockBuddy-Next` 严格聚焦最核心的价值闭环与 AI 工程亮点**：

- **保留并重塑的核心闭环（MVP 必做）**：
  1. **用户认证与隔离体系**：独立注册/登录（JWT + HttpOnly Cookie）、`user_id` 强隔离、管理员/会员等级与 7 天滚动积分制、BYOK（自带大模型 Key）支持。
  2. **A/H 股自选与买卖执行档位体系**：严格分离 A 股（`[012]\.\d{6}`）与港股（`116\.\d{5}`）；支持 1~5 档买卖价（保留末端档位休眠不删原则与配置版本历史 `stock_price_history`）、固定加仓比例（`BUY_ALLOCATION_RATIOS`）及实时行情/决策空间展示。
  3. **两阶段 AI 估值与确定性定价引擎**：Stage 1 联网/RAG 取证（无证据显式拒答）→ Stage 2 有界 JSON 转写（最多 2 次错因修复）→ Java `BigDecimal` 契约复算 & 确定性参考分档推导 → 用户显式确认后才一键应用到自选档位。
  4. **金融垂直 RAG 知识库与受控投研 Agent**：巨潮/港交所公告表格感知切片 + Qdrant 向量 & MySQL `FULLTEXT(ngram)` 混合检索 + `market/secid` 硬过滤防串台 + Rerank + 受控白名单工具 Agent（问段永平 / 深度研报）+ 成果库归档。
  5. **高可用治理与可观测 Eval**：Redis+Lua 限流、分布式 Singleflight 防重复烧 Token、Transactional Outbox + Kafka 异步编排、僵尸任务对账与幂等退款、Prometheus/Grafana 监控 + 30 股离线 Eval 评测基线。
- **明确裁剪出首期的老项目边缘模块**（避免拖慢节奏、稀释重点）：
  - 市场观察大盘（市场温度/融资余额/风格轮动/外部市场 19 指数）、持仓现金流水与截图 OCR、Excel 复杂模板导入、管理员反馈贴图、邮件/SMTP 通知、邀请码运营后台。

---

## 第 2 章：目标全新架构与服务边界

### 2.1 总体架构图

```mermaid
flowchart TD
    Browser["React 18 + TypeScript 前端 (Vite / Nginx :8080)"] -->|REST API + SSE (Cookie / JWT)| JavaCore["Java 主业务中台: core-api (Spring Boot 3.3 + JDK 21 :8081)"]

    JavaCore -->|"HikariCP + Flyway"| MySQL[("MySQL 8.x: 独立纯洁库 stockbuddy_v2")]
    JavaCore -->|"Redisson / Lua 限流 · JWT黑名单 · 行情缓存 · Singleflight"| Redis[("Redis 7.x (:6379)")]
    JavaCore -->|"Transactional Outbox 投递"| Kafka{{"Apache Kafka 3.7+ KRaft (:9092)"}}

    Kafka -->|"stockbuddy.ai.task.dispatch (key=market:secid)"| PyAI["Python 纯 AI 能力服务: ai-engine (FastAPI + aiokafka :8091)"]
    PyAI -->|"stockbuddy.ai.task.event (key=batchId)"| Kafka
    JavaCore -->|"手动 ACK + 确定性校验落库 + SSE推送"| MySQL

    JavaCore -.->|"内网同步 HTTP (HMAC-SHA256 + TraceId + Deadline)"| PyAI
    PyAI -->|"轻量行情/公告适配器"| DataSrc["腾讯行情 / 巨潮 CNINFO / 港交所 HKEX"]
    PyAI -->|"表格感知切片 / RRF 混合检索"| Qdrant[("Qdrant 向量库 (:6333)")]
    PyAI -->|"Stage1 / Stage2 / Agent"| LLM["大模型网关 (DeepSeek / OpenAI 兼容 / BYOK)"]

    JavaCore -->|"Micrometer /actuator/prometheus"| Prom["Prometheus + Grafana"]
```

### 2.2 彻底纯粹的职责边界

| 能力域 | 归属服务 | 设计原则 |
| --- | --- | --- |
| **前端展示与交互** | `apps/web` (React + TS) | 只调用 Java `core-api`（`/api/v2/*`），**完全不知道 Python 服务和 Kafka 的存在** |
| **认证、权限、业务 CRUD** | `services/core-api` (Java) | 注册/登录（BCrypt + JWT）、自选股 CRUD、5 档买卖价校验与历史、积分账本 |
| **高并发与稳定性治理** | `services/core-api` (Java) | Redis+Lua 限流、Singleflight 合并、Transactional Outbox、Kafka 消费、僵尸巡检、Resilience4j 熔断 |
| **确定性金融计算 & 防幻觉终审** | `services/core-api` (Java) | `BigDecimal` 三情景复算、Tick Grid 参考分档引擎、HTML XSS 白名单渲染、写库隔离 |
| **金融数据抓取 & 公告采集** | `services/ai-engine` (Python) | 轻量自包含适配器（腾讯实时行情、巨潮/HKEX 公告 PDF），不依赖老项目任何 `.py` 文件 |
| **金融 RAG & LLM 推理 & Agent** | `services/ai-engine` (Python) | 表格感知切片、Qdrant+BM25 混合检索、Rerank、两阶段估值 Prompt、白名单 Agent、Eval 跑分 |
| **密钥与凭证托管** | `services/ai-engine` (Python) | 统一托管与 Fernet 加解密平台/用户 BYOK API Key；Java 侧只存脱敏展示名（如 `sk-***1234`），**永不接触明文 Key** |

---

## 第 3 章：技术栈与干净的 Monorepo 目录结构

### 3.1 技术栈定型

- **前端 (`apps/web`)**：React 18 + TypeScript 5 + Vite 5 + Tailwind CSS + TanStack Query + ECharts + EventSource (SSE)
- **Java 主业务中台 (`services/core-api`)**：JDK 21（虚拟线程）+ Spring Boot 3.3.x + Spring Security（JWT + Cookie 双支持）+ MyBatis-Plus + HikariCP + Flyway + Redisson + Spring Kafka + Resilience4j + OWASP HTML Sanitizer + Micrometer/Prometheus
- **Python AI 能力服务 (`services/ai-engine`)**：Python 3.12 + FastAPI + `aiokafka` + `httpx` + `pypdf` / `pdfplumber` + `qdrant-client` + `cryptography` + `pymysql` + `redis` + `pytest`
- **基础设施 (`deploy/`)**：MySQL 8.0 + Redis 7.2 + Apache Kafka 3.7 (KRaft) + Qdrant 1.12 + Prometheus + Grafana + Nginx

### 3.2 独立仓库目录结构

```text
StockBuddy-Next/
├── AGENTS.md                             # 全新工程契约（严禁引入任何老项目兼容代码）
├── README.md                             # 一键启动指南与架构图
├── apps/
│   └── web/                              # 【全新】React + TypeScript 前端工作台
│       ├── package.json
│       ├── vite.config.ts
│       └── src/
│           ├── api/                      # 强类型 API Client + SSE 订阅封装
│           ├── pages/
│           │   ├── LoginPage.tsx         # 登录/注册
│           │   ├── WatchlistPage.tsx     # A/H 自选股 + 5 档买卖计划 + 历史快照 + K 线叠加估值区间
│           │   ├── ValuationPage.tsx     # AI 估值发起、实时进度(SSE)、三情景对比、一键应用参考分档
│           │   ├── ResearchPage.tsx      # 金融 RAG 知识库管理 + 受控投研 Agent 对话/研报工作台
│           │   └── SettingsEvalPage.tsx  # 积分流水、BYOK 模型设置、离线 Eval 评测对比面板
│           └── components/
├── services/
│   ├── core-api/                         # 【全新】Java 21 + Spring Boot 3.3 主业务中台 (:8081)
│   │   ├── pom.xml
│   │   └── src/main/
│   │       ├── java/com/stockbuddy/core/
│   │       │   ├── CoreApiApplication.java
│   │       │   ├── common/               # 统一响应体、错误码、TraceMdcFilter、GlobalExceptionHandler
│   │       │   ├── security/             # JwtTokenProvider、JwtAuthFilter、UserContext
│   │       │   ├── config/               # SecurityConfig、KafkaConfig、ResilienceConfig、RedisConfig
│   │       │   ├── domain/
│   │       │   │   ├── entity/           # User, Stock, StockPriceHistory, AiTask, AiTaskItem, AiValuation, PointAccount, OutboxEvent, ResearchRun
│   │       │   │   ├── mapper/           # MyBatis-Plus Mappers
│   │       │   │   └── engine/           # ValuationContractValidator, ReferenceLadderEngine, AllocationPlanCalculator, HtmlSanitizer
│   │       │   ├── governance/           # RedisLuaRateLimiter, ConcurrencySlotManager, SingleflightCoordinator, ProviderHealthCircuitService
│   │       │   ├── service/              # AuthService, WatchlistService, QuoteProxyService, PointLedgerService, ValuationService, OutboxRelayScheduler, TaskEventConsumer, TaskReconcileScheduler, ResearchService, SseProgressBroker
│   │       │   ├── client/               # AiEngineClient (HMAC-SHA256 + Resilience4j)
│   │       │   └── controller/           # AuthController, WatchlistController, ValuationController, TaskController, ResearchController, EvalController, ProfileController
│   │       └── resources/
│   │           ├── application.yml
│   │           ├── lua/                  # rate_limit.lua, slot_acquire.lua, flight_pop.lua
│   │           └── db/migration/         # V1 ~ V4 全新纯洁 DDL（零历史冗余字段）
│   └── ai-engine/                        # 【全新】Python 3.12 纯 AI 能力微服务 (:8091)
│       ├── pyproject.toml
│       ├── main.py                       # FastAPI 内部签名接口 + aiokafka Worker 入口
│       ├── core/                         # config, internal_auth(HMAC), security_crypto(Fernet), llm_client(真实usage采集)
│       ├── providers/                    # 完全重写的轻量数据源：tencent_quotes.py, cninfo_filings.py, hkex_filings.py, web_search.py
│       ├── valuation/                    # 两阶段 Prompt 模板 + stage1_evidence.py + stage2_transcriber.py + runner.py
│       ├── rag/                          # table_chunker.py, ingestor.py, hybrid_retriever.py(Qdrant+BM25+RRF+Rerank), grounding_checker.py
│       ├── agent/                        # bounded_workspace.py(5个白名单工具+步数/时间硬预算), research_runner.py
│       ├── eval/                         # golden_stocks_30.json, run_eval.py
│       └── tests/                        # 纯净独立测试集
└── deploy/
    ├── docker-compose.yml                # 一键编排：MySQL 8 / Redis 7 / Kafka KRaft / Qdrant / Prometheus / Grafana / Nginx
    ├── .env.example
    ├── nginx/default.conf                # 静态托管 React 构建产物 + /api/* -> core-api:8081
    └── prometheus/prometheus.yml
```

---

## 第 4 章：全新纯洁数据库设计（Schema: `stockbuddy_v2`）

彻底抛弃老项目 `db.py` 的历史兼容字段（不再出现 `last_grant_slot`、`result_schema_version=1`、负 `stock_id` 等 hack），设计规范化的干净表结构：

### 4.1 核心 ER 关系与关键改进

1. **自选标的与 AI 任务彻底解耦**：老项目非自选股估值往 `ai_task_stocks` 塞负 ID `-(index+1)`；新版 `ai_task_items` 直接用 **`(market, secid, stock_name)` 作为一等公民身份标识**，`watchlist_stock_id` 可空外键关联 `stocks.id`。
2. **标准枚举与外键清晰**：使用 `VARCHAR` 明确状态枚举 + `created_at` / `updated_at` 统一命名，彻底消除 `started_at` 与 `created_at` 混用。
3. **API 凭证安全隔离**：`ai_provider_profiles` 与 `user_ai_profiles` 存储 `api_key_ciphertext`（Fernet 密文）和 `key_hint`（如 `sk-***1234` 脱敏提示），Java 只读取 `key_hint` 返回前端，**`api_key_ciphertext` 仅由 `ai-engine` 读写与解密**。

### 4.2 全新 Flyway DDL 蓝图（`V1` ~ `V4`）

#### `V1__init_core_business.sql`（用户、自选股、档位历史、积分账本）

```sql
CREATE TABLE users (
    id            BIGINT AUTO_INCREMENT PRIMARY KEY,
    username      VARCHAR(32)  NOT NULL,
    password_hash VARCHAR(120) NOT NULL COMMENT 'BCrypt',
    role          ENUM('USER', 'ADMIN') NOT NULL DEFAULT 'USER',
    vip_level     TINYINT      NOT NULL DEFAULT 0 COMMENT '0=普通 1=VIP 2=SVIP',
    created_at    DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at    DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    UNIQUE KEY uk_username (username)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE stocks (
    id                BIGINT AUTO_INCREMENT PRIMARY KEY,
    user_id           BIGINT       NOT NULL,
    name              VARCHAR(80)  NOT NULL,
    market            ENUM('A_SHARE', 'HK_STOCK') NOT NULL COMMENT 'A/H 实体严格分离',
    secid             VARCHAR(20)  NOT NULL COMMENT 'A股:[012].dddddd / 港股:116.ddddd',
    currency          ENUM('CNY', 'HKD') NOT NULL,
    group_name        VARCHAR(40)  NOT NULL DEFAULT '默认分组',
    buy_levels_count  TINYINT      NOT NULL DEFAULT 4 COMMENT '启用买档数 1..5',
    sell_levels_count TINYINT      NOT NULL DEFAULT 3 COMMENT '启用卖档数 1..5',
    buy_price_1       DECIMAL(12,3) DEFAULT NULL,
    buy_price_2       DECIMAL(12,3) DEFAULT NULL,
    buy_price_3       DECIMAL(12,3) DEFAULT NULL,
    buy_price_4       DECIMAL(12,3) DEFAULT NULL,
    buy_price_5       DECIMAL(12,3) DEFAULT NULL,
    sell_price_1      DECIMAL(12,3) DEFAULT NULL,
    sell_price_2      DECIMAL(12,3) DEFAULT NULL,
    sell_price_3      DECIMAL(12,3) DEFAULT NULL,
    sell_price_4      DECIMAL(12,3) DEFAULT NULL,
    sell_price_5      DECIMAL(12,3) DEFAULT NULL,
    deleted           TINYINT(1)   NOT NULL DEFAULT 0,
    created_at        DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at        DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    UNIQUE KEY uk_user_market_secid (user_id, market, secid, deleted),
    KEY idx_user_deleted (user_id, deleted)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 仅记录稳定的执行档位变更，绝不把动态行情写入配置历史
CREATE TABLE stock_price_history (
    id              BIGINT AUTO_INCREMENT PRIMARY KEY,
    stock_id        BIGINT      NOT NULL,
    user_id         BIGINT      NOT NULL,
    change_source   ENUM('MANUAL', 'AI_APPLY_RESULTS', 'RESTORE') NOT NULL,
    snapshot_json   JSON        NOT NULL COMMENT '变更前后 buy_price_1..5 / sell_price_1..5',
    created_at      DATETIME    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    KEY idx_stock_user (stock_id, user_id, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE ai_point_accounts (
    user_id       BIGINT   PRIMARY KEY,
    balance       INT      NOT NULL DEFAULT 0,
    period_start  DATE     NOT NULL,
    updated_at    DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE ai_point_ledger (
    id              BIGINT AUTO_INCREMENT PRIMARY KEY,
    user_id         BIGINT       NOT NULL,
    change_points   INT          NOT NULL,
    balance_after   INT          NOT NULL,
    action          ENUM('WEEKLY_GRANT', 'PERIOD_RESET', 'BATCH_CHARGE', 'ITEM_REFUND') NOT NULL,
    ref_id          VARCHAR(64)  DEFAULT NULL,
    idempotency_key VARCHAR(96)  DEFAULT NULL,
    detail          VARCHAR(255) DEFAULT NULL,
    created_at      DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE KEY uk_ledger_idem (idempotency_key),
    KEY idx_user_created (user_id, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE ai_profiles (
    id                 BIGINT AUTO_INCREMENT PRIMARY KEY,
    owner_user_id      BIGINT       DEFAULT NULL COMMENT 'NULL=全站系统配置, 非NULL=用户BYOK',
    provider_name      VARCHAR(64)  NOT NULL,
    api_base           VARCHAR(255) NOT NULL,
    model_name         VARCHAR(120) NOT NULL,
    fallback_model     VARCHAR(120) DEFAULT NULL,
    api_key_ciphertext TEXT         DEFAULT NULL COMMENT '仅 ai-engine 使用 Fernet 读写解密',
    key_hint           VARCHAR(32)  DEFAULT NULL COMMENT '脱敏展示如 sk-***8f2a',
    thinking_enabled   TINYINT(1)   NOT NULL DEFAULT 1,
    web_search_enabled TINYINT(1)   NOT NULL DEFAULT 1,
    is_active          TINYINT(1)   NOT NULL DEFAULT 1,
    created_at         DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at         DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    UNIQUE KEY uk_owner (owner_user_id, provider_name)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE system_settings (
    setting_key   VARCHAR(64)  PRIMARY KEY,
    setting_value VARCHAR(255) NOT NULL,
    updated_at    DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
```

#### `V2__init_ai_orchestration.sql`（批次、子任务、Outbox、估值结果、受控研究任务）

```sql
CREATE TABLE ai_batches (
    batch_id          VARCHAR(40) PRIMARY KEY,
    user_id           BIGINT      NOT NULL,
    batch_type        ENUM('VALUATION', 'RESEARCH') NOT NULL,
    status            ENUM('RUNNING', 'CANCELLING', 'CANCELLED', 'DONE', 'ERROR') NOT NULL DEFAULT 'RUNNING',
    ai_source         ENUM('SITE', 'BYOK') NOT NULL DEFAULT 'SITE',
    total_count       INT         NOT NULL,
    success_count     INT         NOT NULL DEFAULT 0,
    failed_count      INT         NOT NULL DEFAULT 0,
    points_charged    INT         NOT NULL DEFAULT 0,
    created_at        DATETIME    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    finished_at       DATETIME    DEFAULT NULL,
    KEY idx_user_created (user_id, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE ai_task_items (
    id                 BIGINT AUTO_INCREMENT PRIMARY KEY,
    sub_task_id        VARCHAR(64)  NOT NULL,
    batch_id           VARCHAR(40)  NOT NULL,
    user_id            BIGINT       NOT NULL,
    watchlist_stock_id BIGINT       DEFAULT NULL COMMENT '可空：支持全市场未加自选标的直接估值',
    stock_name         VARCHAR(80)  NOT NULL,
    market             ENUM('A_SHARE', 'HK_STOCK') NOT NULL,
    secid              VARCHAR(20)  NOT NULL,
    status             ENUM('PENDING','DISPATCHED','RUNNING','SUCCEEDED','PARTIAL_DEGRADED','FAILED','CANCELLED') NOT NULL DEFAULT 'PENDING',
    singleflight_role  ENUM('NONE', 'LEADER', 'FOLLOWER') NOT NULL DEFAULT 'NONE',
    cache_hit          TINYINT(1)   NOT NULL DEFAULT 0,
    degraded           TINYINT(1)   NOT NULL DEFAULT 0,
    model_used         VARCHAR(120) DEFAULT NULL,
    repair_attempts    INT          NOT NULL DEFAULT 0,
    prompt_tokens      INT          DEFAULT NULL,
    completion_tokens  INT          DEFAULT NULL,
    latency_ms         INT          DEFAULT NULL,
    error_code         VARCHAR(64)  DEFAULT NULL,
    error_message      VARCHAR(500) DEFAULT NULL,
    result_id          BIGINT       DEFAULT NULL,
    unit_points        INT          NOT NULL DEFAULT 0,
    refunded           TINYINT(1)   NOT NULL DEFAULT 0,
    dispatched_at      DATETIME     DEFAULT NULL,
    finished_at        DATETIME     DEFAULT NULL,
    created_at         DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at         DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    UNIQUE KEY uk_sub_task_id (sub_task_id),
    KEY idx_batch_status (batch_id, status),
    KEY idx_stale_scan (status, dispatched_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE ai_valuations (
    id                BIGINT AUTO_INCREMENT PRIMARY KEY,
    user_id           BIGINT       NOT NULL,
    batch_id          VARCHAR(40)  NOT NULL,
    watchlist_stock_id BIGINT      DEFAULT NULL,
    market            ENUM('A_SHARE', 'HK_STOCK') NOT NULL,
    secid             VARCHAR(20)  NOT NULL,
    stock_name        VARCHAR(80)  NOT NULL,
    currency          ENUM('CNY', 'HKD') NOT NULL,
    engine_version    VARCHAR(40)  NOT NULL,
    data_as_of        DATE         DEFAULT NULL,
    weighted_value    DECIMAL(12,3) DEFAULT NULL COMMENT 'Java BigDecimal 服务端复算值',
    uncertainty       ENUM('LOW', 'MEDIUM', 'HIGH') DEFAULT NULL,
    quality_flags     JSON         DEFAULT NULL,
    scenarios_json    JSON         DEFAULT NULL COMMENT '校验后的 bear/base/bull 三情景',
    citations_json    JSON         DEFAULT NULL COMMENT '证据引用溯源列表',
    full_report_md    MEDIUMTEXT   NOT NULL,
    sanitized_html    LONGTEXT     NOT NULL,
    structure_status  ENUM('OK', 'DEGRADED_TEXT_ONLY') NOT NULL,
    created_at        DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    KEY idx_user_secid (user_id, market, secid, created_at),
    KEY idx_batch (batch_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE research_reports (
    id                BIGINT AUTO_INCREMENT PRIMARY KEY,
    user_id           BIGINT       NOT NULL,
    batch_id          VARCHAR(40)  NOT NULL,
    method_type       ENUM('COMPANY_DEEP', 'ASK_DYP') NOT NULL,
    market            ENUM('A_SHARE', 'HK_STOCK') NOT NULL,
    secid             VARCHAR(20)  NOT NULL,
    question_text     VARCHAR(500) DEFAULT NULL,
    tool_steps_used   INT          NOT NULL DEFAULT 0,
    citations_json    JSON         DEFAULT NULL,
    grounding_score   DECIMAL(5,2) DEFAULT NULL COMMENT '带 [chunk_uid] 引用覆盖率',
    numeric_mismatch  INT          NOT NULL DEFAULT 0,
    report_markdown   MEDIUMTEXT   NOT NULL,
    sanitized_html    LONGTEXT     NOT NULL,
    created_at        DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    KEY idx_user_created (user_id, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE ai_outbox_events (
    id             BIGINT AUTO_INCREMENT PRIMARY KEY,
    event_id       VARCHAR(64)  NOT NULL,
    aggregate_id   VARCHAR(64)  NOT NULL,
    topic          VARCHAR(100) NOT NULL,
    message_key    VARCHAR(64)  NOT NULL,
    trace_id       VARCHAR(64)  NOT NULL,
    payload_json   MEDIUMTEXT   NOT NULL,
    status         ENUM('NEW', 'SENT', 'FAILED') NOT NULL DEFAULT 'NEW',
    retry_count    INT          NOT NULL DEFAULT 0,
    next_retry_at  DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    last_error     VARCHAR(500) DEFAULT NULL,
    created_at     DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at     DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    UNIQUE KEY uk_event_id (event_id),
    KEY idx_poll (status, next_retry_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
```

- `V3__init_rag_metadata.sql` 与 `V4__init_ai_eval.sql`：沿用与完善 `rag_documents`、`rag_chunks_meta`（`FULLTEXT ngram`）、`ai_eval_runs`、`ai_eval_cases`（仅将 `market` 对齐为 `ENUM('A_SHARE', 'HK_STOCK')`）。

---

## 第 5 章：Java 主业务中台（`core-api`）核心设计

### 5.1 全业务 REST API + SSE 契约（`/api/v2/*`）

Java 完全自主承载全部对外接口，前后端契约通过 SpringDoc OpenAPI 自动生成 TypeScript 类型：

| 分组 | 接口清单 | 核心职责 |
| --- | --- | --- |
| **认证** | `POST /api/v2/auth/register`, `login`, `logout`, `GET /me` | BCrypt 校验 + 生成 JWT 写入 `HttpOnly` Cookie（`stockbuddy_token`） |
| **自选与档位** | `GET/POST /api/v2/stocks`, `PUT/DELETE /api/v2/stocks/{id}`, `GET /api/v2/stocks/{id}/history`, `POST /restore` | A/H 校验、1~5 档买卖价单调性与非零校验、末端休眠保护、实时行情融合返回 |
| **AI 估值** | `POST /api/v2/valuations/batches`, `POST /apply`, `GET /stocks/{market}/{secid}/valuations` | 准入限流 → Singleflight → 行锁扣分 → Outbox 建单；读取时动态推导只读参考分档；确认后更新自选 |
| **任务与实时推送** | `GET /api/v2/batches`, `GET /batches/{id}`, `POST /batches/{id}/cancel`, `GET /batches/{id}/stream` (SSE) | 查询实时状态；**SSE 推送取代前端轮询**（Kafka 事件落库后立即推送给前端进度条） |
| **RAG 与投研** | `POST /api/v2/rag/ingest`, `POST /api/v2/rag/search`, `POST /api/v2/research/runs`, `GET /research/runs/{id}` | Java 鉴权并签名透传至 `ai-engine` 内部 RAG；或经 Kafka 异步调度受控投研 Agent |
| **积分 / BYOK / Eval** | `GET /api/v2/points`, `PUT /api/v2/profiles/byok`, `GET /api/v2/eval/runs` | 查看 7 天积分流水；配置 BYOK（Java 加密转交 `ai-engine`）；展示 30 股离线评测对比数据 |

### 5.2 核心工程机制（Java 侧四大支柱）

1. **高并发防雪崩与省 Token 闭环**：
   - Redis+Lua 滑动窗口限流 + 用户/全站并发槽位控制；
   - 语义缓存 `sb2:val:cache:{engineVersion}:{market}:{secid}:{yyyy-MM-dd}` + **分布式 Singleflight**（Leader 抢锁 + `TransactionSynchronization` 回滚释锁 + Lua 原子弹出 Followers 批量克隆落库）。
2. **分布式事务与防丢失**：
   - 扣积分（`SELECT ... FOR UPDATE`）+ 建单 + 写 `ai_outbox_events` 同事务提交；
   - `OutboxRelayScheduler` 拿到 Kafka `acks=all` 后 CAS 将子任务推进为 `DISPATCHED`；
   - `TaskReconcileScheduler` 每 30s 扫描超时僵尸子任务，通过 `refunded` CAS + `uk_ledger_idem` 唯一键精确退款。
3. **Resilience4j 熔断与自动恢复**：
   - 内部 HTTP 调用接入 `@CircuitBreaker` + `@TimeLimiter` + `@Retry`；
   - 滑动窗口同时记录 `OK` 与 `RETRYABLE_UPSTREAM_TIMEOUT` / `NON_RETRYABLE_CREDENTIAL_EXHAUSTED`，支持凭证耗尽秒熔断（拦截不扣分）与上游稳定后自动切回深度模型。
4. **确定性金融护栏（全 `BigDecimal`）**：
   - `ValuationContractValidator`：三情景完备性、正数与 `low <= mid <= high`、概率和 `[99, 101]`、服务端独立复算加权现值、宽幅预警；
   - `ReferenceLadderEngine`：标准 Tick Grid（`>100→1`, `>30→0.5`, `>=2→0.1`, `<2→0.01`）、买 `FLOOR` / 卖 `CEILING`、几何步长边界、固定加仓比例计算；
   - `HtmlSanitizer`：OWASP 白名单清洗防 XSS。

---

## 第 6 章：Python 纯 AI 能力服务（`ai-engine`）设计

彻底摆脱老代码，所有模块从零按整洁代码重构，总代码量控制在约 2,500~3,500 行精悍范围内：

### 6.1 轻量自包含数据源适配器（`providers/`）
- `tencent_quotes.py`：批量请求 `qt.gtimg.cn` 获取 A/H 股最新价、涨跌幅、PE/PB/市值、股息率，支持内存+Redis 短缓存，带熔断与超时（3s）。
- `cninfo_filings.py` & `hkex_filings.py`：按 `secid` 拉取近 2 年年报/季报 PDF 直链（A 股巨潮、港股披露易），彻底隔离 A/H 口径。
- `web_search.py`：可插拔检索器（模型原生联网 / Bocha / Tavily / 公开财经搜索回退）。

### 6.2 两阶段 AI 估值与受控 Agent（`valuation/` & `agent/`）
- **两阶段估值**：
  - Stage 1：组装冻结财报与行情快照 + 行业自适应价值研究 Prompt，强制联网/RAG 取证，无有效证据显式返回 `EVIDENCE_INSUFFICIENT`；
  - Stage 2：关闭联网与思考，有界 JSON 转写（最多 2 次带错因修复），若仍失败则降级返回 `PARTIAL_DEGRADED` 保留 Stage 1 原文；
  - 真实解析上游 LLM API 返回的 `usage.prompt_tokens` / `usage.completion_tokens` 精确回传给 Java（不再估算）。
- **受控投研 Agent (`bounded_workspace.py`)**：
  - 严格白名单 5 个工具：`research_plan`、`rag_search`、`fetch_disclosures`、`read_quote_snapshot`、`decimal_calculate`；
  - 硬约束 `max_tool_steps = 8` 与 `deadline_epoch_ms` 倒计时中止；
  - 结束后经 `grounding_checker.py` 校验 `[chunk_uid]` 引用覆盖率与财务数字算术自洽性。

### 6.3 金融垂直 RAG（`rag/`）
- **表格感知切片 (`table_chunker.py`)**：`pdfplumber` 提取 PDF 表格转为完整 Markdown Table，保留表头与单位（`is_table=1`），正文按标题路径分块记录 `section_path` 与 `page_no`。
- **混合检索 + 强过滤 (`hybrid_retriever.py`)**：Qdrant 向量检索前置 `must: [market, secid]` 硬过滤 + MySQL `FULLTEXT(ngram)` 关键词检索 → RRF 融合（$k=60$）→ Cross-Encoder Rerank → 返回 Top-8 带 `chunk_uid` 证据块。

### 6.4 Kafka 防 Rebalance 与内部 HMAC 鉴权
- `aiokafka` 消费 `stockbuddy.ai.task.dispatch`：`enable_auto_commit=False`、`max_poll_records=1`、`max_poll_interval_ms=600000`，发布 `stockbuddy.ai.task.event`（Key=`batchId`）成功后再提交 Offset；非法报文路由 `stockbuddy.ai.task.dlq`。
- 内部 HTTP 接口（`/internal/v1/quotes/batch`、`/internal/v1/rag/ingest`、`/internal/v1/rag/search`、`/internal/v1/crypto/seal-key`、`/internal/v1/health`）全量校验 `X-Timestamp`（防重放）、`X-Signature`（HMAC-SHA256）、`X-Trace-Id`、`X-Deadline-Ms`。

---

## 第 7 章：全新工程实施路线图（共 4 个阶段，约 2~3 周完成）

### Phase A：基础设施与 Java 核心业务基座（第 1 周前半）
| 编号 | 任务内容 | 核心交付物 |
| --- | --- | --- |
| **A-01** | 独立工程脚手架 & Docker 全套编排 | `deploy/docker-compose.yml`（Kafka KRaft、Redis 7、Qdrant、Prometheus、Grafana、Nginx）+ `V1~V4` Flyway DDL |
| **A-02** | Java 安全认证与用户隔离体系 | `JwtTokenProvider`、`JwtAuthFilter`、`AuthController`（Cookie+JWT、BCrypt） |
| **A-03** | A/H 自选股、5 档买卖计划与历史版本 | `WatchlistController`、`WatchlistService`、`AllocationPlanCalculator`、休眠档位保护与还原 |
| **A-04** | Java 积分账本与并发治理基座 | `PointLedgerService`（7 天周期+行锁+幂等退款）、Redis+Lua 限流与槽位、`HmacSigner` & `AiEngineClient` |

### Phase B：AI 估值链路 & Kafka 异步闭环（第 1 周后半）
| 编号 | 任务内容 | 核心交付物 |
| --- | --- | --- |
| **B-01** | Python `ai-engine` 基础骨架与轻量行情/公告采集 | `providers/`（腾讯行情 + 巨潮/HKEX）、`core/security_crypto.py`、`/internal/v1/quotes/batch` |
| **B-02** | Java 估值编排、Singleflight、Outbox & SSE | `ValuationService`、`SingleflightCoordinator`、`OutboxRelayScheduler`、`SseProgressBroker` |
| **B-03** | Python 两阶段估值 `aiokafka` Worker | `valuation/` 两阶段执行器 + Redis 取消检查点 + 真实 `usage` Token 解析 + 防 Rebalance 消费循环 |
| **B-04** | Java 确定性终审、参考分档与消费收口 | `TaskEventConsumer`、`TaskReconcileScheduler`、`ValuationContractValidator`、`ReferenceLadderEngine`、`HtmlSanitizer`、`ProviderHealthCircuitService` |

### Phase C：金融垂直 RAG + 受控投研 Agent（第 2 周）
| 编号 | 任务内容 | 核心交付物 |
| --- | --- | --- |
| **C-01** | 表格感知 PDF 解析与 Qdrant+BM25 混合检索 | `rag/table_chunker.py`、`ingestor.py`、`hybrid_retriever.py`、`/internal/v1/rag/*` |
| **C-02** | 受控投研 Agent 与数值核对护栏 | `agent/bounded_workspace.py`、`research_runner.py`、`rag/grounding_checker.py`、Java `ResearchController` |

### Phase D：React TS 前端工作台 + 监控 + 30 股 Eval（第 3 周）
| 编号 | 任务内容 | 核心交付物 |
| --- | --- | --- |
| **D-01** | React + TS 前端工作台 | 登录、自选股与 5 档买卖计划弹窗、AI 估值 SSE 进度与三情景对比抽屉、RAG 投研工作台、Eval 看板 |
| **D-02** | 全链路监控大盘与 30 股离线 Eval | Grafana 面板 JSON、30 股对比跑分脚本（产出可量化的离线对照评测指标） |

---

## 第 8 章：核心架构设计优势

1. **代码边界清晰，没有历史包袱**：包结构、表结构、接口命名、前后端类型定义统一规范，无需维护兼容旧表的冗余字段或旧端口进程。
2. **完整覆盖「Java 业务中台 + AI 工程」双栈关键能力**：
   - **Java 硬核底盘**：JDK 21 虚拟线程、JWT + HttpOnly Cookie、Redis+Lua 限流、Singleflight 防雪崩、Transactional Outbox、Kafka 分区保序 & 防 Rebalance、悲观锁+幂等键退款、Resilience4j 熔断自愈、SSE 实时推送。
   - **AI 应用核心深度**：概率生成与 `BigDecimal` 确定性计算分离、Stage 1 无证据拒答 + Stage 2 有界修复、金融财报表格切片 + `market/secid` 硬过滤 RAG + RRF + Rerank、受控白名单 Agent 预算治理、30 股离线 Eval 对照评测。
3. **一键容器化启动与本地验证体验佳**：一条 `docker compose up -d` + 启动 Java/Python/Vite 即可在浏览器完整体验全栈 AI 金融投研平台。
