-- V13.1 (MySQL): make the run-specific columns nullable so manually imported reports
-- (source_type = IMPORT) and archived rows are representable.
ALTER TABLE research_reports MODIFY COLUMN batch_id VARCHAR(40) NULL;
ALTER TABLE research_reports
    MODIFY COLUMN method_type ENUM('COMPANY_DEEP', 'ASK_DYP') NULL;
ALTER TABLE research_reports MODIFY COLUMN question_text VARCHAR(500) NULL;
