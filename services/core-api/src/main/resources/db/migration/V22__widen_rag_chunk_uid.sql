-- ============================================================
-- V22: 放宽 rag_chunks_meta.chunk_uid 长度至 VARCHAR(128)
--
--   * RagService 使用 64 位 SHA-256 doc_uid，切片器追加 -p{page}-t{idx}/-c{idx}
--     后长度超过 64 字符，导致真实 PDF 入库触发 MySQL Data too long (1406)。
-- ============================================================

ALTER TABLE rag_chunks_meta
    MODIFY COLUMN chunk_uid VARCHAR(128) NOT NULL;
