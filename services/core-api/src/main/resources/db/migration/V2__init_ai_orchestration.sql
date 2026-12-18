-- ============================================================
-- V2: AI 编排（批次、子任务、Outbox、估值结果、受控研究任务）
-- ============================================================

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
    KEY idx_batches_user_created (user_id, created_at)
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
    KEY idx_reports_user_created (user_id, created_at)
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
    KEY idx_outbox_poll (status, next_retry_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
