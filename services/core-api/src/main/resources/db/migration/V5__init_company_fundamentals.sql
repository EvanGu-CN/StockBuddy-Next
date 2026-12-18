-- ============================================================
-- V5: 公司域 — 财务快照（E-04）
-- 报告期唯一：同一 (market, secid, report_date, report_type) 只保留一行
-- 金额 DECIMAL(18,4)，比率 DECIMAL(10,4)，缺失一律 NULL（禁止补 0 / 跨期填充）
-- ============================================================

CREATE TABLE fundamental_snapshots (
    id           BIGINT AUTO_INCREMENT PRIMARY KEY,
    market       ENUM('A_SHARE', 'HK_STOCK') NOT NULL COMMENT 'A/H 实体严格分离',
    secid        VARCHAR(20)   NOT NULL COMMENT 'A股:[012].dddddd / 港股:116.ddddd',
    report_date  DATE          NOT NULL COMMENT '报告期截止日，Asia/Shanghai 口径',
    report_type  VARCHAR(16)   NOT NULL COMMENT 'Q1 / H1 / Q3 / ANNUAL / OTHER',
    currency     ENUM('CNY', 'HKD') NOT NULL COMMENT 'A股 CNY / 港股 HKD',
    revenue      DECIMAL(18,4) DEFAULT NULL COMMENT '营业收入（元）',
    net_profit   DECIMAL(18,4) DEFAULT NULL COMMENT '归母净利润（元）',
    roe          DECIMAL(10,4) DEFAULT NULL COMMENT '净资产收益率（%）',
    eps          DECIMAL(10,4) DEFAULT NULL COMMENT '基本每股收益',
    bvps         DECIMAL(10,4) DEFAULT NULL COMMENT '每股净资产',
    revenue_yoy  DECIMAL(10,4) DEFAULT NULL COMMENT '营业收入同比（%）',
    profit_yoy   DECIMAL(10,4) DEFAULT NULL COMMENT '归母净利润同比（%）',
    source       VARCHAR(40)   NOT NULL COMMENT 'EASTMONEY 等',
    fetched_at   DATETIME      NOT NULL COMMENT '上游抓取时间',
    created_at   DATETIME      NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE KEY uk_fund_mkt_secid_date_type (market, secid, report_date, report_type)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
