-- ============================================================
-- V11: 统一异步任务模型 ai_jobs / ai_job_steps（H-05 / 设计 4.4、5.2 V12）
--
--   * 扇出型任务继续使用 ai_batches + ai_task_items；
--   * 单实例长任务（体检、发现、深度研报、资讯解读）统一进入 ai_jobs；
--   * 同一事务内完成积分扣费、建 job、写 outbox；
--   * valuation_mode 同步补齐到批次/子任务/估值结果，与 F-06 的透传口径一致。
-- ============================================================

CREATE TABLE ai_jobs (
    job_id           VARCHAR(40)  PRIMARY KEY,
    user_id          BIGINT       NOT NULL,
    job_type         ENUM('OVERVIEW_DIGEST', 'HOLDING_HEALTH', 'DISCOVERY_SCOPE',
                          'DISCOVERY_RUN', 'RESEARCH_RUN') NOT NULL,
    status           ENUM('QUEUED', 'RUNNING', 'CANCELLING', 'CANCELLED', 'DONE', 'PARTIAL', 'ERROR')
                     NOT NULL DEFAULT 'QUEUED',
    ai_source        ENUM('SITE', 'BYOK') NOT NULL DEFAULT 'SITE',
    points_charged   INT          NOT NULL DEFAULT 0,
    progress_current INT          NOT NULL DEFAULT 0,
    progress_total   INT          NOT NULL DEFAULT 0,
    progress_text    VARCHAR(255) DEFAULT NULL,
    input_json       JSON         NOT NULL,
    result_type      VARCHAR(32)  DEFAULT NULL,
    result_id        VARCHAR(64)  DEFAULT NULL,
    idempotency_key  VARCHAR(96)  NOT NULL,
    trace_id         VARCHAR(64)  NOT NULL,
    error_code       VARCHAR(64)  DEFAULT NULL,
    error_message    VARCHAR(500) DEFAULT NULL,
    heartbeat_at     DATETIME     DEFAULT NULL,
    started_at       DATETIME     DEFAULT NULL,
    finished_at      DATETIME     DEFAULT NULL,
    created_at       DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at       DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    UNIQUE KEY uk_job_idem (idempotency_key),
    KEY idx_user_created (user_id, created_at),
    KEY idx_status_heartbeat (status, heartbeat_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE ai_job_steps (
    id          BIGINT AUTO_INCREMENT PRIMARY KEY,
    job_id      VARCHAR(40)  NOT NULL,
    step_no     INT          NOT NULL,
    step_key    VARCHAR(64)  NOT NULL,
    status      ENUM('RUNNING', 'DONE', 'FAILED', 'SKIPPED') NOT NULL,
    output_json JSON         DEFAULT NULL,
    started_at  DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    finished_at DATETIME     DEFAULT NULL,
    UNIQUE KEY uk_job_step (job_id, step_no),
    KEY idx_job (job_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

ALTER TABLE ai_batches
    ADD COLUMN valuation_mode ENUM('QUICK', 'COMPREHENSIVE') NOT NULL DEFAULT 'COMPREHENSIVE';
ALTER TABLE ai_task_items
    ADD COLUMN valuation_mode ENUM('QUICK', 'COMPREHENSIVE') NOT NULL DEFAULT 'COMPREHENSIVE';
ALTER TABLE ai_valuations
    ADD COLUMN valuation_mode ENUM('QUICK', 'COMPREHENSIVE') NOT NULL DEFAULT 'COMPREHENSIVE';
