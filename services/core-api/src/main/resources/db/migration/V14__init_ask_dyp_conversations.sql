-- ============================================================
-- V14: 问段永平（Ask DYP）对话域（J-07 / 设计 5.2 V9）
--
--   * 该通道是唯一不走 Kafka 的 AI 能力：Java 同步透传 Python SSE；
--   * 上下文严格绑定 (context_market, context_secid)，A/H 不串股；
--   * 消息按轮落库，真实 Token 指标与引用一并保存。
-- ============================================================

CREATE TABLE research_conversations (
    id             BIGINT AUTO_INCREMENT PRIMARY KEY,
    user_id        BIGINT       NOT NULL,
    title          VARCHAR(120) NOT NULL,
    context_market ENUM('A_SHARE', 'HK_STOCK') DEFAULT NULL,
    context_secid  VARCHAR(20)  DEFAULT NULL,
    created_at     DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at     DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    KEY idx_conv_user (user_id, updated_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE research_messages (
    id                BIGINT AUTO_INCREMENT PRIMARY KEY,
    conversation_id   BIGINT       NOT NULL,
    role              ENUM('USER', 'ASSISTANT', 'SYSTEM') NOT NULL,
    content_md        MEDIUMTEXT   NOT NULL,
    sanitized_html    LONGTEXT     DEFAULT NULL,
    citations_json    JSON         DEFAULT NULL,
    prompt_tokens     INT          DEFAULT NULL,
    completion_tokens INT          DEFAULT NULL,
    model_name        VARCHAR(120) DEFAULT NULL,
    created_at        DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    KEY idx_conv_id (conversation_id, id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
