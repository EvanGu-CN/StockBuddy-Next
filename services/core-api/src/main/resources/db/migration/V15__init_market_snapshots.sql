-- ============================================================
-- V15: 市场观察域 — 指数快照 / 指数估值日频 / 市场广度 / 行业板块（N-02 / G 阶段）
-- 公共客观数据：不含 user_id，对所有登录用户一致（AGENTS §3.2 的隔离只约束私有业务）
-- 指数与板块都不是股票实体：禁止写入 stocks / 自选 / 估值，代码列不使用 (market, secid)
-- 金额与比率一律 DECIMAL；上游缺失一律 NULL（禁止补 0 / 跨日填充）
-- ============================================================

-- 指数最新快照：每个指数只保留一行（按 index_code upsert）
CREATE TABLE market_index_quotes (
    index_code   VARCHAR(16)   NOT NULL COMMENT '指数代码（白名单），非股票 secid',
    em_secid     VARCHAR(20)   NOT NULL COMMENT '东方财富指数 id，如 1.000001 / 100.HSI',
    region       ENUM('CN', 'HK', 'US') NOT NULL COMMENT 'CN=A股指数 / HK / US',
    name         VARCHAR(60)   NOT NULL,
    currency     VARCHAR(8)    NOT NULL COMMENT 'CNY / HKD / USD',
    last_price   DECIMAL(18,4) DEFAULT NULL,
    change_amt   DECIMAL(18,4) DEFAULT NULL,
    change_pct   DECIMAL(10,4) DEFAULT NULL COMMENT '涨跌幅（%）',
    open_price   DECIMAL(18,4) DEFAULT NULL,
    high_price   DECIMAL(18,4) DEFAULT NULL,
    low_price    DECIMAL(18,4) DEFAULT NULL,
    prev_close   DECIMAL(18,4) DEFAULT NULL,
    turnover     DECIMAL(24,4) DEFAULT NULL COMMENT '成交额（元），上游缺失则 NULL',
    as_of        DATETIME      DEFAULT NULL COMMENT '上游行情时点；源未给出则为 NULL',
    source       VARCHAR(40)   NOT NULL COMMENT 'EASTMONEY 等',
    fetched_at   DATETIME      NOT NULL COMMENT '抓取时间（Asia/Shanghai）',
    created_at   DATETIME      NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at   DATETIME      NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (index_code)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 指数估值日频：只落原始序列，分位数由 Java BigDecimal 实时复算，不落库
CREATE TABLE index_valuation_daily (
    id            BIGINT AUTO_INCREMENT PRIMARY KEY,
    index_code    VARCHAR(16)   NOT NULL,
    trade_date    DATE          NOT NULL COMMENT '交易日（Asia/Shanghai）',
    close_price   DECIMAL(18,4) DEFAULT NULL,
    peg           DECIMAL(12,4) DEFAULT NULL COMMENT '源字段名 peg；语义未官方确认，不派生 PB',
    source        VARCHAR(40)   NOT NULL,
    fetched_at    DATETIME      NOT NULL,
    created_at    DATETIME      NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE KEY uk_index_val (index_code, trade_date),
    KEY idx_index_val_date (trade_date)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 市场广度：每个交易日一行；无法证明的家数保持 NULL（绝不估算）
CREATE TABLE market_breadth_daily (
    trade_date    DATE          NOT NULL,
    total_count   INT           DEFAULT NULL,
    up_count      INT           DEFAULT NULL,
    down_count    INT           DEFAULT NULL,
    flat_count    INT           DEFAULT NULL,
    unknown_count INT           DEFAULT NULL COMMENT '停牌/无涨跌幅家数；无法证明时为 NULL',
    limit_up      INT           DEFAULT NULL,
    limit_down    INT           DEFAULT NULL,
    method        VARCHAR(32)   NOT NULL COMMENT 'PAGE_BINARY_SEARCH 等',
    source        VARCHAR(40)   NOT NULL,
    fetched_at    DATETIME      NOT NULL,
    created_at    DATETIME      NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (trade_date)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 行业板块：仅保留当日 Top 涨跌与主力净流入（板块代码 f13=90，不是股票 secid）
CREATE TABLE market_sector_daily (
    id              BIGINT AUTO_INCREMENT PRIMARY KEY,
    trade_date      DATE          NOT NULL,
    sector_code     VARCHAR(16)   NOT NULL,
    sector_name     VARCHAR(60)   NOT NULL,
    kind            ENUM('GAINER', 'LOSER', 'INFLOW') NOT NULL,
    rank_no         INT           NOT NULL,
    last_price      DECIMAL(18,4) DEFAULT NULL,
    change_pct      DECIMAL(10,4) DEFAULT NULL,
    market_cap      DECIMAL(24,4) DEFAULT NULL,
    main_net_inflow DECIMAL(24,4) DEFAULT NULL COMMENT '主力净流入（元），上游缺失则 NULL',
    source          VARCHAR(40)   NOT NULL,
    fetched_at      DATETIME      NOT NULL,
    created_at      DATETIME      NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE KEY uk_sector_day (trade_date, kind, sector_code),
    KEY idx_sector_day_kind (trade_date, kind, rank_no)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
