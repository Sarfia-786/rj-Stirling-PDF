ALTER TABLE rj_stirling_pdf_core_f01_queue_f01 DROP CONSTRAINT ck_r43_f01_queue_state;
ALTER TABLE rj_stirling_pdf_core_f01_queue_f01 ADD CONSTRAINT ck_r43_f01_queue_state
    CHECK (state IN ('QUEUED', 'RUNNING', 'COMPLETED', 'FAILED', 'CANCELLED'));
