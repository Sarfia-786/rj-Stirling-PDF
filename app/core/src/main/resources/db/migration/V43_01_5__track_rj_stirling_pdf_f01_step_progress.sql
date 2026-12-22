ALTER TABLE rj_stirling_pdf_core_f01_queue_f01 ADD COLUMN completed_steps INTEGER NOT NULL DEFAULT 0;
ALTER TABLE rj_stirling_pdf_core_f01_queue_f01 ADD COLUMN total_steps INTEGER NOT NULL DEFAULT 0;
ALTER TABLE rj_stirling_pdf_core_f01_queue_f01 ADD CONSTRAINT ck_r43_f01_step_progress
    CHECK (completed_steps >= 0 AND completed_steps <= total_steps AND total_steps <= 64);
