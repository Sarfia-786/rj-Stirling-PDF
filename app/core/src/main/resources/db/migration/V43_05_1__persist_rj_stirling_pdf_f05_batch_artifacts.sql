CREATE TABLE IF NOT EXISTS rj_stirling_pdf_core_f05_artifact_f05 (
    job_id VARCHAR(64) PRIMARY KEY,
    artifact_bytes BYTEA NOT NULL,
    CONSTRAINT fk_rj_f05_artifact_job
        FOREIGN KEY (job_id)
        REFERENCES rj_stirling_pdf_core_f05_state_f05 (id)
        ON DELETE CASCADE
);
