ALTER TABLE rj_stirling_pdf_core_f01_queue_f01
    ADD COLUMN attempt_count INTEGER NOT NULL DEFAULT 0 CHECK (attempt_count >= 0);
ALTER TABLE rj_stirling_pdf_core_f01_queue_f01 ADD COLUMN next_attempt_at TIMESTAMP;
