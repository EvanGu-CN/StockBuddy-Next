-- ============================================================
-- V13: 成果库演进与不可变历史版本（J-01 / 设计 5.2 V9）
--
--   * research_reports 在 V2 原表上演进，不新建同名表；
--   * 历史行 source_type 回填为 DEEP_RESEARCH；
--   * 正文快照（report_markdown / sanitized_html）保留为「当前版本」，
--     不可变历史写入 research_report_revisions；
--   * 可空化 batch_id / method_type / question_text 的 DDL 放在
--     db/vendor/{mysql,h2}/V13.1 中执行（ENUM/MODIFY 差异）。
-- ============================================================

ALTER TABLE research_reports
    ADD COLUMN source_type ENUM('VALUATION', 'DEEP_RESEARCH', 'DISCOVERY', 'NEWS_DIGEST',
                                'ASK_DYP', 'IMPORT') NOT NULL DEFAULT 'DEEP_RESEARCH';
ALTER TABLE research_reports ADD COLUMN title VARCHAR(200) DEFAULT NULL;
ALTER TABLE research_reports ADD COLUMN summary VARCHAR(500) DEFAULT NULL;
ALTER TABLE research_reports ADD COLUMN current_revision_id BIGINT DEFAULT NULL;
ALTER TABLE research_reports
    ADD COLUMN status ENUM('ACTIVE', 'ARCHIVED') NOT NULL DEFAULT 'ACTIVE';
ALTER TABLE research_reports ADD COLUMN deleted TINYINT(1) NOT NULL DEFAULT 0;

-- 历史数据回填：V2 时代只有深度研报与问段永平两类运行产物
UPDATE research_reports SET source_type = 'DEEP_RESEARCH' WHERE source_type IS NULL;
UPDATE research_reports SET status = 'ACTIVE' WHERE status IS NULL;
UPDATE research_reports SET deleted = 0 WHERE deleted IS NULL;
UPDATE research_reports
SET title = CONCAT(market, ' ', secid, ' 投研报告')
WHERE title IS NULL OR title = '';

CREATE INDEX idx_reports_source ON research_reports (user_id, source_type, created_at);
CREATE INDEX idx_reports_target ON research_reports (user_id, market, secid);

CREATE TABLE research_report_revisions (
    id             BIGINT AUTO_INCREMENT PRIMARY KEY,
    report_id      BIGINT       NOT NULL,
    revision_no    INT          NOT NULL,
    content_md     MEDIUMTEXT   NOT NULL,
    content_hash   VARCHAR(64)  NOT NULL COMMENT 'SHA-256 of content_md',
    citations_json JSON         DEFAULT NULL,
    engine_version VARCHAR(40)  DEFAULT NULL,
    model_name     VARCHAR(120) DEFAULT NULL,
    created_at     DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE KEY uk_report_rev (report_id, revision_no),
    KEY idx_rev_report (report_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE research_report_links (
    report_id   BIGINT      NOT NULL,
    target_type VARCHAR(32) NOT NULL COMMENT 'VALUATION / STOCK / THEME',
    target_id   VARCHAR(64) NOT NULL,
    PRIMARY KEY (report_id, target_type, target_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
