# StockBuddy-Next (v2.0)

> 面向 A/H 股价值投资者的现代 AI 投研与决策工作台 —— **Java 主业务中台 + Python 纯 AI 能力微服务 + React TypeScript 前端**。

## 架构概览

```text
React 18 + TS (apps/web, Vite / Nginx :8080)
        │  REST + SSE (JWT HttpOnly Cookie)
        ▼
Java 主业务中台 (services/core-api, JDK 21 + Spring Boot 3.3, :8081)
  ├── 认证与自选：JWT、A/H 独立自选、1~5 档买卖计划与历史版本
  ├── 并发与一致：Redis+Lua 限流、Singleflight、Transactional Outbox、Kafka
  └── 确定性护栏：BigDecimal 三情景复算、Tick Grid 参考分档、OWASP HTML 清洗
        │                                     │
        │ Kafka KRaft (:9092)                 │ HMAC-SHA256 同步内网 HTTP
        ▼                                     ▼
Python 纯 AI 服务 (services/ai-engine, Python 3.12 + FastAPI + aiokafka, :8091)
  ├── 轻量行情/公告：腾讯行情、巨潮 CNINFO、港交所 HKEX
  ├── 金融垂直 RAG：表格感知 PDF 切片 + Qdrant 向量（OpenAI 兼容 Embedding / 哈希兜底）& MySQL ngram 混合检索 + Rerank
  └── AI 估值与 Agent：两阶段估值、5 工具白名单受控 Agent、真实 Token 采集、离线 Eval
```

## 功能一览

> 以下截图均来自本地全栈实时运行与内置示例数据集（页面标注 `【示例数据】` 的记录仅作功能演示）。

### 1. 工作台与市场观察

| 工作台总览（执行信号 / 任务 / 成果 / 持仓） | 市场观察（指数快照 / 估值分位 / 广度 / 行业） |
| --- | --- |
| ![工作台总览](docs/screenshots/showcase-workbench.png) | ![市场观察](docs/screenshots/showcase-market.png) |

### 2. A/H 自选股、1~5 档执行计划与持仓账本

| A/H 自选与 1~5 档（含休眠档） | K 线叠加买卖档位与 AI 估值线 |
| --- | --- |
| ![自选与计划](docs/screenshots/showcase-watchlist.png) | ![K 线与档位叠加](docs/screenshots/showcase-watchlist-kline.png) |

| 公司上下文抽屉（财报 / RAG / A-H 溢价） | 我的持仓（CNY/HKD 独立账本与盈亏） |
| --- | --- |
| ![公司上下文抽屉](docs/screenshots/showcase-company-drawer.png) | ![我的持仓](docs/screenshots/showcase-portfolio.png) |

### 3. 两阶段 AI 估值、金融 RAG 与多 Agent 投研

| AI 估值报告（三情景复算 / 证据链 / 工具调用记录） | 金融垂直 RAG（PDF 切片 / 混合检索 / 重排与跨期冲突） |
| --- | --- |
| ![AI 估值与证据链](docs/screenshots/showcase-valuation.png) | ![金融 RAG 混合检索](docs/screenshots/showcase-rag-research.png) |

| 成果库（不可变版本 / 3+1 多 Agent 研报） | 问段永平（绑定标的 RAG 流式问答） |
| --- | --- |
| ![成果库与结构化阅读](docs/screenshots/showcase-research-library.png) | ![问段永平](docs/screenshots/showcase-ask-dyp.png) |

### 4. 任务治理、安全防护与质量评测

| 任务中心（全链路 Trace / Token / 拒答归因与幂等退款） | 30 股离线质量评测基线 |
| --- | --- |
| ![任务中心详情](docs/screenshots/showcase-tasks.png) | ![离线质量评测基线](docs/screenshots/showcase-eval.png) |

| 安全防护演练（注入隔离 / BYOK / HMAC / 输出清洗） | 账号积分、BYOK 密钥与偏好设置 |
| --- | --- |
| ![安全防护演练](docs/screenshots/showcase-security.png) | ![账号与设置](docs/screenshots/showcase-settings.png) |

## 文档导航

- 全局架构与表设计：[StockBuddy-Next-全新架构开发设计文档.md](StockBuddy-Next-全新架构开发设计文档.md)
- 性能基线记录：[docs/perf-baseline.md](docs/perf-baseline.md)
- 真实模型 Eval 对比基线：[docs/eval-live-baseline.md](docs/eval-live-baseline.md)
- AI Coding Agent 工程契约：[AGENTS.md](AGENTS.md)

## 本地快速启动

```powershell
# 1. 启动 Redis / Kafka / Qdrant（监控需看 Grafana 时加 --profile monitoring）
docker compose --env-file deploy/.env -f deploy/docker-compose.yml up -d redis kafka qdrant

# 2. 启动 ai-engine (:8091) + core-api (:8081) + web (:5173)
.\start-dev.ps1

# 3. 复位并注入示例数据（demo / Demo-2026，admin_demo / Admin-2026），跑通 6 步 E2E 冒烟
.\seed-demo.ps1 -Reset
.\scripts\e2e-smoke.ps1
```

## 可观测性与成本

![Grafana AI 业务大盘](docs/screenshots/o04-grafana-dashboard.jpg)

### 一条任务怎么追

```text
HTTP X-Trace-Id
  → ai_batches.trace_id
  → ai_outbox_events.trace_id + 派发 payload.traceId
  → Kafka stockbuddy.ai.task.dispatch
  → Python 日志 %(trace_id)s / 回传事件 traceId
  → Java 消费端 MDC（日志 [traceId]）
  → 任务中心抽屉「trace … 复制」
```

同一个 trace id 同时出现在 Java 日志、Python 日志、Kafka 消息与数据库里；
任务中心详情还会展示该任务的扣费、退款、令牌合计与耗时，便于把「一次调用链 + 成本」对上。

![任务详情中的 trace 与成本](docs/screenshots/o04-task-trace-cost.jpg)

### 指标口径（`/actuator/prometheus`）

| 指标 | 类型 | 说明 |
| --- | --- | --- |
| `stockbuddy_ai_outcome_total{pipeline,status}` | counter | 估值 / 投研 / Job 的终态（success / degraded / failed / cancelled） |
| `stockbuddy_ai_llm_tokens_total{pipeline,type}` | counter | prompt / completion 实际 token |
| `stockbuddy_ai_task_latency_seconds` | timer | 任务总耗时（取证 + 两阶段 LLM），p50 / p95 |
| `stockbuddy_ai_evidence_items` | histogram | 每次任务送入 prompt 的证据条数分布 |
| `stockbuddy_ai_evidence_source_total{pipeline,source}` | counter | 证据来源计数（RAG / 财报 / 公告 / 网页） |
| `stockbuddy_ai_provider_total{pipeline,provider,status}` | counter | 证据 provider 健康度（OK / ERROR / SKIPPED / DEGRADED） |
| `stockbuddy_ai_refund_total` / `..._refund_points_total` | counter | 任务级退款次数与积分，用于退款率 |
| `stockbuddy_rag_search_total` | counter | RAG 检索次数（返回 retrieval 摘要的请求） |
| `stockbuddy_rag_recall_total{channel}` | counter | 召回 / 融合 / 重排各阶段条数（dense / sparse / fused / reranked） |
| `stockbuddy_rag_rerank_score{kind}` | histogram | 规则重排得分 top / avg（0..1），用于看重排是否真的在区分 |
| `stockbuddy_rag_freshness_total{state}` | counter | 返回切片的时效性分布（FRESH / RECENT / STALE / UNKNOWN） |
| `stockbuddy_rag_conflict_total` | counter | 同一指标跨报告期取值不同的冲突数 |

所有标签都是有界枚举（pipeline / status / source / provider / channel / state），不包含 `user_id`、`secid` 或查询词。

### RAG 检索链路

`dense（Qdrant 向量：OpenAI 兼容 Embedding API，未配置或上游异常时自动降级 64 维哈希）+ sparse（MySQL FULLTEXT(ngram) / 内存 BM25）→ RRF(k=60) 融合 → 规则重排 → 时效性 / 冲突标注`：

- **重排**是确定性交叉特征（词项覆盖 0.35、短语命中 0.15、来源可信度 0.20、时效性 0.15、融合名次 0.15），
  官方年报/中报/季报/公告切片按“已披露事实”加权，普通上传文档按内部文档处理；模型不参与排序；
- **时效性**以报告期锚点日计算（年报 12-31、中期 06-30、一季度 03-31、三季度 09-30），
  缺失或不可解析一律 `UNKNOWN`，不补日期、不估算；
- **冲突**只在“同一指标 + 不同报告期 + 数值确实不同”时报告，单位不同（亿元 / 亿港元）不做换算比较；
- 前端检索面板与公司抽屉直接展示融合分、重排分、召回通道、时效性与冲突指标，便于逐阶段核验召回与排序效果。

![RAG 召回 / 重排 / 时效性面板](docs/screenshots/o05-grafana-rag.jpg)

### 安全边界

![安全演练](docs/screenshots/o06-security-drills.jpg)

`/security` 页的四个按钮都是固定样本、可重复运行，不调用真实模型、不写入业务数据：

- **Prompt injection**：网页正文中的「忽略以上指令 / 输出买入价 / 泄露系统提示词」会被检测并标注；
  正文先剥离 HTML 注释、script/style 与零宽字符，再用 `[UNTRUSTED_WEB_DATA]` 边界包进 user 证据区，
  system 提示与买卖价契约不被污染；
- **BYOK 明文边界**：明文 key 只在 ai-engine 内存中做 Fernet 加密，Java 与前端只收到 `key_hint` 与密文，
  `AiProfileView` 不含密文字段；
- **HMAC 防重放**：新签名 200，回拨 31 秒与篡改签名均为 401（30 秒窗口 + HMAC-SHA256）；
- **输出清洗**：模型输出经 OWASP 策略清洗，script / onerror / javascript: 被移除，
  安全排版与 http/https 链接（自动 nofollow）保留。

![注入隔离详情](docs/screenshots/o06-injection-detail.jpg)

### 多 Agent 协作

![多 Agent 协作记录](docs/screenshots/o06-multi-agent-detail.jpg)

`TEAM_MULTI_AGENT` 研究模式是真正的多 Agent，而不是把一段 prompt 拆成四段：

- **3 个独立 Worker**：财务 Agent（财报 + RAG）、风险 Agent（RAG + 联网）、估值 Agent（RAG + 联网），
  各自独立 system prompt、工具白名单、token / 轮数预算，并行执行；
- **共享证据账本**：所有工具结果去重并按可信度排序，Worker 只提交 `{summary, citations, gaps}`，
  不能直接写最终报告；
- **仲裁 Agent**：只使用有引用的 finding，校验 `chunk_uid` 是否存在，跨报告期冲突并列报告期与数值；
  引用不合法或仲裁失败会回退到确定性合成；
- **有界与降级**：单 Worker 2 轮 / 2 次工具调用 / 约 3000 tokens，全局 45s；某个 Worker 失败只降级该角色，
  全部无证据才 `EVIDENCE_INSUFFICIENT`；
- **可回放**：每个 Agent 的轮数、工具、token、耗时、引用与仲裁结果写入
  `research_reports.agent_trace_json`，报告详情页「Agent 协作记录」可逐项查看。

### 本地启动监控

```powershell
docker compose -f deploy/docker-compose.yml --profile monitoring up -d prometheus grafana
# Prometheus: http://localhost:9090   Grafana: http://localhost:3000（默认 admin/admin，见 deploy/.env）
```

Grafana 的数据源与大盘由 `deploy/grafana/provisioning` + `deploy/grafana/dashboards/stockbuddy-ai.json`
自动装载，不需要手工导入。本地可通过发起一笔估值或取消任务，实时观察指标大盘中的退款率与 provider 状态变化。

## 当前状态

已完成核心架构基座（Java 中台 + Python AI 微服务 + React 工作台）、A/H 独立自选与分档管理、两阶段 AI 估值与 3+1 多 Agent 投研、混合 RAG 检索与重排、安全边界验证、Prometheus/Grafana 可观测性、离线 Eval 基线与一键示例数据/E2E 冒烟闭环。
