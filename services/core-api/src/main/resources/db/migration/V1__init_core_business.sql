-- ============================================================
-- V1: 核心业务（用户、自选股、档位历史、积分账本、AI 配置）
-- StockBuddy-Next 全新纯洁 Schema，无任何老库冗余列
-- ============================================================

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
    KEY idx_ledger_user_created (user_id, created_at)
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
