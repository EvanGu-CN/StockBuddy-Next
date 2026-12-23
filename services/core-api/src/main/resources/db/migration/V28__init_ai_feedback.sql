-- ============================================================
-- V28: Online AI feedback & badcase-to-eval flywheel
-- ============================================================

CREATE TABLE ai_feedback (
    id             BIGINT AUTO_INCREMENT PRIMARY KEY,
    owner_user_id  BIGINT       NOT NULL,
    target_type    VARCHAR(24)  NOT NULL,
    target_id      VARCHAR(64)  NOT NULL,
    market         VARCHAR(16)  DEFAULT NULL,
    secid          VARCHAR(20)  DEFAULT NULL,
    stock_name     VARCHAR(80)  DEFAULT NULL,
    rating         VARCHAR(8)   NOT NULL,
    reason_tag     VARCHAR(32)  DEFAULT NULL,
    comment        VARCHAR(500) DEFAULT NULL,
    prompt_snippet VARCHAR(500) DEFAULT NULL,
    status         VARCHAR(24)  NOT NULL DEFAULT 'OPEN',
    eval_case_id   BIGINT       DEFAULT NULL,
    created_at     DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at     DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    UNIQUE KEY uk_feedback_owner_target (owner_user_id, target_type, target_id),
    KEY idx_feedback_owner_rating (owner_user_id, rating, status)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
