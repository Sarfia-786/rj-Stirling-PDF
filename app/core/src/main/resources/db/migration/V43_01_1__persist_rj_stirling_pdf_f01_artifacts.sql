CREATE TABLE IF NOT EXISTS rj_stirling_pdf_core_f01_artifact_f01 (
    record_id VARCHAR(64) PRIMARY KEY,
    pdf_bytes BYTEA NOT NULL,
    CONSTRAINT fk_r43_f01_artifact_record
        FOREIGN KEY (record_id)
        REFERENCES rj_stirling_pdf_core_f01_state_f01 (id)
        ON DELETE CASCADE
);
