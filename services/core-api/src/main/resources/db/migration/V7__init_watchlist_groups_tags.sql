-- ============================================================
-- V7: 自选域 — 多对多分组与标签（F-01）
-- 替代 V1 的单值 stocks.group_name：先迁移历史数据，再删除旧列
-- ============================================================

CREATE TABLE stock_groups (
    id         BIGINT AUTO_INCREMENT PRIMARY KEY,
    user_id    BIGINT      NOT NULL,
    name       VARCHAR(40) NOT NULL,
    sort_order INT         NOT NULL DEFAULT 0,
    created_at DATETIME    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE KEY uk_group_user_name (user_id, name)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE stock_group_members (
    stock_id BIGINT NOT NULL,
    group_id BIGINT NOT NULL,
    PRIMARY KEY (stock_id, group_id),
    KEY idx_group_id (group_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE stock_tags (
    id         BIGINT AUTO_INCREMENT PRIMARY KEY,
    user_id    BIGINT      NOT NULL,
    name       VARCHAR(20) NOT NULL,
    color      VARCHAR(16) DEFAULT NULL,
    sort_order INT         NOT NULL DEFAULT 0,
    created_at DATETIME    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE KEY uk_tag_user_name (user_id, name)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE stock_tag_assignments (
    stock_id BIGINT NOT NULL,
    tag_id   BIGINT NOT NULL,
    PRIMARY KEY (stock_id, tag_id),
    KEY idx_tag_id (tag_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 历史单分组迁入多对多结构：每个 (user_id, group_name) 只建一条分组
INSERT INTO stock_groups (user_id, name, sort_order)
SELECT user_id, group_name, 0
FROM stocks
WHERE deleted = 0 AND group_name IS NOT NULL AND group_name <> ''
GROUP BY user_id, group_name;

-- 每只未删除自选建立一条成员关系
INSERT INTO stock_group_members (stock_id, group_id)
SELECT s.id, g.id
FROM stocks s
JOIN stock_groups g ON g.user_id = s.user_id AND g.name = s.group_name
WHERE s.deleted = 0 AND s.group_name IS NOT NULL AND s.group_name <> '';

-- 迁移完成后移除旧列，分组唯一事实源改为 stock_groups / stock_group_members
ALTER TABLE stocks DROP COLUMN group_name;
