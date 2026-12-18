-- V11.1 (MySQL): extend the point ledger action enum for job charge/refund and admin adjust.
ALTER TABLE ai_point_ledger
    MODIFY COLUMN action ENUM('WEEKLY_GRANT', 'PERIOD_RESET', 'BATCH_CHARGE', 'ITEM_REFUND',
                              'JOB_CHARGE', 'JOB_REFUND', 'ADMIN_ADJUST') NOT NULL;
