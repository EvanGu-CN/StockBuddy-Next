-- ============================================================
-- V6: 公司/市场域 — 估值历史快照与 A/H 双重上市对照（E-05）
-- 日频 PE/PB 仅用于历史分位，动态行情绝不写入 stocks
-- ============================================================

CREATE TABLE valuation_snapshots (
    id             BIGINT AUTO_INCREMENT PRIMARY KEY,
    market         ENUM('A_SHARE', 'HK_STOCK') NOT NULL,
    secid          VARCHAR(20)   NOT NULL,
    trade_date     DATE          NOT NULL COMMENT '交易日（Asia/Shanghai）',
    pe_ttm         DECIMAL(12,4) DEFAULT NULL COMMENT '滚动市盈率',
    pb             DECIMAL(12,4) DEFAULT NULL COMMENT '市净率（MRQ）',
    dividend_yield DECIMAL(10,4) DEFAULT NULL COMMENT '股息率（%），上游缺失则 NULL',
    source         VARCHAR(40)   NOT NULL COMMENT 'EASTMONEY 等',
    created_at     DATETIME      NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE KEY uk_val_snap (market, secid, trade_date)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- A/H 双重上市对照：两侧都是独立实体，仅用于计算溢价，绝不合并持仓或档位
CREATE TABLE ah_pairs (
    id           BIGINT AUTO_INCREMENT PRIMARY KEY,
    a_market     ENUM('A_SHARE', 'HK_STOCK') NOT NULL,
    a_secid      VARCHAR(20) NOT NULL,
    h_market     ENUM('A_SHARE', 'HK_STOCK') NOT NULL,
    h_secid      VARCHAR(20) NOT NULL,
    company_name VARCHAR(80) NOT NULL,
    verified     TINYINT(1)  NOT NULL DEFAULT 0 COMMENT '1=已人工/在线核对',
    created_at   DATETIME    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE KEY uk_ah_pair (a_secid, h_secid)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 预置样本均通过 /api/v2/stocks/resolve 在线核对过 A 股与 H 股代码
INSERT INTO ah_pairs (a_market, a_secid, h_market, h_secid, company_name, verified) VALUES
('A_SHARE', '1.601318', 'HK_STOCK', '116.02318', '中国平安', 1),
('A_SHARE', '1.600036', 'HK_STOCK', '116.03968', '招商银行', 1),
('A_SHARE', '1.600030', 'HK_STOCK', '116.06030', '中信证券', 1),
('A_SHARE', '1.601899', 'HK_STOCK', '116.02899', '紫金矿业', 1),
('A_SHARE', '0.002594', 'HK_STOCK', '116.01211', '比亚迪', 1),
('A_SHARE', '1.601088', 'HK_STOCK', '116.01088', '中国神华', 1),
('A_SHARE', '1.603259', 'HK_STOCK', '116.02359', '药明康德', 1),
('A_SHARE', '1.601633', 'HK_STOCK', '116.02333', '长城汽车', 1),
('A_SHARE', '1.601628', 'HK_STOCK', '116.02628', '中国人寿', 1),
('A_SHARE', '1.600690', 'HK_STOCK', '116.06690', '海尔智家', 1),
('A_SHARE', '1.601398', 'HK_STOCK', '116.01398', '工商银行', 1),
('A_SHARE', '1.601658', 'HK_STOCK', '116.01658', '邮储银行', 1);
