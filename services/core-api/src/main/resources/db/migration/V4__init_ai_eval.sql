-- ============================================================
-- V4: AI Eval（30 股离线评测运行与用例）
-- ============================================================

CREATE TABLE ai_eval_runs (
    id                 BIGINT AUTO_INCREMENT PRIMARY KEY,
    run_uid            VARCHAR(64)   NOT NULL,
    mode               VARCHAR(32)   NOT NULL COMMENT 'DRY_RUN / LIVE',
    strategy           VARCHAR(64)   NOT NULL COMMENT 'single_stage / two_stage / cache_singleflight',
    dataset_name       VARCHAR(64)   NOT NULL,
    engine_version     VARCHAR(40)   NOT NULL,
    status             ENUM('RUNNING', 'DONE', 'FAILED') NOT NULL DEFAULT 'RUNNING',
    total_cases        INT           NOT NULL DEFAULT 0,
    ok_cases           INT           NOT NULL DEFAULT 0,
    degraded_cases     INT           NOT NULL DEFAULT 0,
    failed_cases       INT           NOT NULL DEFAULT 0,
    avg_latency_ms     INT           DEFAULT NULL,
    avg_prompt_tokens  INT           DEFAULT NULL,
    avg_completion_tokens INT        DEFAULT NULL,
    citation_coverage  DECIMAL(5,2)  DEFAULT NULL,
    summary_json       JSON          DEFAULT NULL,
    started_at         DATETIME      NOT NULL DEFAULT CURRENT_TIMESTAMP,
    finished_at        DATETIME      DEFAULT NULL,
    UNIQUE KEY uk_run_uid (run_uid)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE ai_eval_cases (
    id                BIGINT AUTO_INCREMENT PRIMARY KEY,
    run_uid           VARCHAR(64)   NOT NULL,
    market            ENUM('A_SHARE', 'HK_STOCK') NOT NULL,
    secid             VARCHAR(20)   NOT NULL,
    stock_name        VARCHAR(80)   NOT NULL,
    category          VARCHAR(32)   NOT NULL,
    structure_status  ENUM('OK', 'DEGRADED_TEXT_ONLY', 'FAILED') NOT NULL,
    latency_ms        INT           DEFAULT NULL,
    prompt_tokens     INT           DEFAULT NULL,
    completion_tokens INT           DEFAULT NULL,
    repair_attempts   INT           NOT NULL DEFAULT 0,
    degraded          TINYINT(1)    NOT NULL DEFAULT 0,
    weighted_value    DECIMAL(12,3) DEFAULT NULL,
    citation_count    INT           NOT NULL DEFAULT 0,
    score             DECIMAL(5,2)  DEFAULT NULL,
    created_at        DATETIME      NOT NULL DEFAULT CURRENT_TIMESTAMP,
    KEY idx_run (run_uid),
    KEY idx_run_market_secid (run_uid, market, secid)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
