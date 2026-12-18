-- ============================================================
-- V23: 用户级联网搜索 API 配置（TAVILY / BOCHA / SERPER / BRAVE）
-- 明文密钥仅在 ai-engine 内存解密，Java 与前端仅持有密文与脱敏尾号
-- ============================================================

CREATE TABLE search_profiles (
    id                 BIGINT AUTO_INCREMENT PRIMARY KEY,
    owner_user_id      BIGINT       NOT NULL,
    provider_name      VARCHAR(64)  NOT NULL,
    provider_type      VARCHAR(32)  NOT NULL DEFAULT 'TAVILY',
    api_base           VARCHAR(255) NOT NULL,
    search_topic       VARCHAR(32)  DEFAULT NULL,
    api_key_ciphertext TEXT         NOT NULL COMMENT '仅 ai-engine 使用 Fernet 读写解密',
    key_hint           VARCHAR(32)  DEFAULT NULL COMMENT '脱敏展示如 tvl***8f2a',
    is_active          TINYINT(1)   NOT NULL DEFAULT 1,
    created_at         DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at         DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    UNIQUE KEY uk_search_owner_name (owner_user_id, provider_name),
    KEY idx_search_owner_active (owner_user_id, is_active)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
