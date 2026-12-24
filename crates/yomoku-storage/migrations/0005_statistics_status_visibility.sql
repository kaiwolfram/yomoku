ALTER TABLE statistics_settings
    ADD COLUMN hidden_status_mask INTEGER NOT NULL DEFAULT 0
    CHECK (hidden_status_mask BETWEEN 0 AND 31);
