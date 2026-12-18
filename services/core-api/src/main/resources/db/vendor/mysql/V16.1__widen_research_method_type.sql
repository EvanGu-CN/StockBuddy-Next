-- V16.1 (MySQL): method_type 由 ENUM 改为 VARCHAR(32)。
-- 原因：N-03 新增 TEAM_FOUR_VIEW，ENUM 会截断写入并抛
-- "Data truncated for column 'method_type'"，导致研究批次卡在 RUNNING。
-- 改为 VARCHAR 后，新增研究方法不再需要改表结构（取值仍由服务端白名单校验）。
ALTER TABLE research_reports MODIFY COLUMN method_type VARCHAR(32) DEFAULT NULL;
