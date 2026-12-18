-- ============================================================
-- V10: 持仓账本域（H-01 / H-02 / H-05）
--
-- 设计要点（第 5.2 节 V6 持仓域 / 第 7.8 节）：
--   * 现金按币种独立，CNY / HKD 永不合并；
--   * holdings 是可由流水重建的快照缓存，holding_transactions 才是事实源；
--   * A/H 实体通过 (user_id, market, secid) 唯一键严格隔离；
--   * 所有金额 DECIMAL，禁止 FLOAT/DOUBLE。
-- ============================================================

CREATE TABLE portfolio_cash_accounts (
    user_id        BIGINT        NOT NULL,
    currency       ENUM('CNY', 'HKD') NOT NULL,
    available_cash DECIMAL(18,4) NOT NULL DEFAULT 0.0000,
    updated_at     DATETIME      NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    PRIMARY KEY (user_id, currency)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE holdings (
    id                BIGINT        AUTO_INCREMENT PRIMARY KEY,
    user_id           BIGINT        NOT NULL,
    stock_id          BIGINT        DEFAULT NULL COMMENT '可空：支持手工录入未加自选的持仓',
    stock_name        VARCHAR(80)   NOT NULL,
    market            ENUM('A_SHARE', 'HK_STOCK') NOT NULL,
    secid             VARCHAR(20)   NOT NULL,
    currency          ENUM('CNY', 'HKD') NOT NULL,
    quantity          DECIMAL(18,4) NOT NULL DEFAULT 0.0000,
    average_cost      DECIMAL(12,4) NOT NULL DEFAULT 0.0000,
    target_weight_pct DECIMAL(6,2)  DEFAULT NULL,
    created_at        DATETIME      NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at        DATETIME      NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    UNIQUE KEY uk_holding_user_mkt_secid (user_id, market, secid),
    KEY idx_holding_user_currency (user_id, currency)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE holding_transactions (
    id           BIGINT        AUTO_INCREMENT PRIMARY KEY,
    user_id      BIGINT        NOT NULL,
    holding_id   BIGINT        NOT NULL,
    stock_name   VARCHAR(80)   NOT NULL,
    market       ENUM('A_SHARE', 'HK_STOCK') NOT NULL,
    secid        VARCHAR(20)   NOT NULL,
    currency     ENUM('CNY', 'HKD') NOT NULL,
    tx_type      ENUM('OPENING', 'BUY', 'SELL', 'DIVIDEND', 'FEE', 'ADJUSTMENT') NOT NULL,
    trade_date   DATE          NOT NULL,
    quantity     DECIMAL(18,4) NOT NULL DEFAULT 0.0000,
    price        DECIMAL(12,4) NOT NULL DEFAULT 0.0000,
    fee          DECIMAL(12,4) NOT NULL DEFAULT 0.0000,
    cash_amount  DECIMAL(18,4) DEFAULT NULL COMMENT '分红/费用/调整的现金金额；为空时按 quantity*price 推导',
    realized_pnl DECIMAL(18,4) DEFAULT NULL COMMENT '仅 SELL 由账本引擎回填',
    note         VARCHAR(255)  DEFAULT NULL,
    created_at   DATETIME      NOT NULL DEFAULT CURRENT_TIMESTAMP,
    KEY idx_tx_user_date (user_id, trade_date),
    KEY idx_tx_holding_date (holding_id, trade_date, id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE holding_health_reports (
    id              BIGINT      AUTO_INCREMENT PRIMARY KEY,
    user_id         BIGINT      NOT NULL,
    job_id          VARCHAR(40) DEFAULT NULL,
    prompt_version  VARCHAR(32) NOT NULL,
    model_name      VARCHAR(120) DEFAULT NULL,
    snapshot_json   JSON        DEFAULT NULL,
    report_markdown MEDIUMTEXT  NOT NULL,
    sanitized_html  LONGTEXT    NOT NULL,
    created_at      DATETIME    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    KEY idx_health_user_created (user_id, created_at),
    KEY idx_health_job (job_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
