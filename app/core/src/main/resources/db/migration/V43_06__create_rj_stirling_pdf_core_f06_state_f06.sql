CREATE TABLE IF NOT EXISTS rj_stirling_pdf_core_f06_state_f06 (
    id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(128) NOT NULL,
    idempotency_key VARCHAR(255) NOT NULL,
    payload_sha256 VARCHAR(64) NOT NULL,
    state VARCHAR(32) NOT NULL,
    version BIGINT NOT NULL DEFAULT 1,
    document_sha256 VARCHAR(64) NOT NULL,
    signer_cn VARCHAR(255) NOT NULL,
    cert_fingerprint_sha256 VARCHAR(64) NOT NULL,
    signature_hex VARCHAR(512) NOT NULL,
    signature_algorithm VARCHAR(64) NOT NULL,
    rrf_score DOUBLE PRECISION NOT NULL DEFAULT 0.0,
    audit_checksum VARCHAR(64) NOT NULL,
    degraded_fallback_used BOOLEAN NOT NULL DEFAULT FALSE,
    latency_ms BIGINT NOT NULL DEFAULT 0,
    created_at TIMESTAMP NOT NULL,
    updated_at TIMESTAMP NOT NULL,
    CONSTRAINT uq_r43_f06_tenant_idem UNIQUE (tenant_id, idempotency_key)
);

CREATE INDEX IF NOT EXISTS idx_r43_f06_tenant_signer
    ON rj_stirling_pdf_core_f06_state_f06 (tenant_id, signer_cn, state);

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_core_f06_audit_f06 (
    id VARCHAR(64) PRIMARY KEY,
    record_id VARCHAR(64) NOT NULL,
    tenant_id VARCHAR(128) NOT NULL,
    seq_no INT NOT NULL,
    transition_state VARCHAR(32) NOT NULL,
    prev_checksum VARCHAR(64) NOT NULL,
    entry_checksum VARCHAR(64) NOT NULL,
    event_type VARCHAR(128) NOT NULL,
    created_at TIMESTAMP NOT NULL,
    CONSTRAINT fk_r43_f06_audit_record
        FOREIGN KEY (record_id)
        REFERENCES rj_stirling_pdf_core_f06_state_f06 (id)
        ON DELETE CASCADE
);
