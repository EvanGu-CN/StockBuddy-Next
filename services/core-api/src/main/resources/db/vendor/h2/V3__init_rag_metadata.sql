-- ============================================================
-- V3 (H2): RAG 元数据。H2 不支持 ngram FULLTEXT，测试用普通索引替代。
-- ============================================================

CREATE TABLE rag_documents (
    id            BIGINT AUTO_INCREMENT PRIMARY KEY,
    doc_uid       VARCHAR(64)  NOT NULL,
    user_id       BIGINT       DEFAULT NULL,
    market        ENUM('A_SHARE', 'HK_STOCK') NOT NULL,
    secid         VARCHAR(20)  NOT NULL,
    stock_name    VARCHAR(80)  NOT NULL,
    fiscal_period VARCHAR(16)  DEFAULT NULL,
    source_type   ENUM('ANNUAL_REPORT','INTERIM_REPORT','QUARTERLY_REPORT','ANNOUNCEMENT','OTHER') NOT NULL,
    title         VARCHAR(255) NOT NULL,
    source_url    VARCHAR(500) DEFAULT NULL,
    file_name     VARCHAR(255) DEFAULT NULL,
    file_hash     CHAR(64)     DEFAULT NULL,
    page_count    INT          DEFAULT NULL,
    status        ENUM('PENDING','PARSED','FAILED') NOT NULL DEFAULT 'PENDING',
    created_at    DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at    DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    UNIQUE KEY uk_doc_uid (doc_uid),
    KEY idx_doc_market_secid (market, secid),
    KEY idx_doc_user (user_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE rag_chunks_meta (
    id             BIGINT AUTO_INCREMENT PRIMARY KEY,
    chunk_uid      VARCHAR(64)  NOT NULL,
    doc_uid        VARCHAR(64)  NOT NULL,
    market         ENUM('A_SHARE', 'HK_STOCK') NOT NULL,
    secid          VARCHAR(20)  NOT NULL,
    fiscal_period  VARCHAR(16)  DEFAULT NULL,
    source_type    VARCHAR(32)  NOT NULL,
    is_table       TINYINT(1)   NOT NULL DEFAULT 0,
    section_path   VARCHAR(255) DEFAULT NULL,
    page_no        INT          DEFAULT NULL,
    content        MEDIUMTEXT   NOT NULL,
    token_count    INT          NOT NULL DEFAULT 0,
    qdrant_point_id VARCHAR(64) DEFAULT NULL,
    created_at     DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE KEY uk_chunk_uid (chunk_uid),
    KEY idx_doc (doc_uid),
    KEY idx_chunk_market_secid (market, secid),
    KEY idx_content (content)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
