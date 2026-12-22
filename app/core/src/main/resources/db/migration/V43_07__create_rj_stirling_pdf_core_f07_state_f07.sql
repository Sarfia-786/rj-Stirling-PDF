-- R43-F07: Zero-Knowledge RAM-Only Processing
CREATE TABLE IF NOT EXISTS rj_stirling_pdf_core_f07_state_f07 (
    id VARCHAR(128) PRIMARY KEY,
    tenant_id VARCHAR(128) NOT NULL,
    idempotency_key VARCHAR(256) NOT NULL,
    payload_sha256 VARCHAR(64) NOT NULL,
    state VARCHAR(64) NOT NULL,
    version BIGINT NOT NULL DEFAULT 1,
    plaintext_sha256 VARCHAR(64) NOT NULL,
    ciphertext_sha256 VARCHAR(64) NOT NULL,
    iv_hex VARCHAR(32) NOT NULL,
    cipher_algorithm VARCHAR(64) NOT NULL,
    zeroized_bytes BIGINT NOT NULL,
    webhook_target VARCHAR(512) NOT NULL,
    webhook_status VARCHAR(64) NOT NULL,
    backoff_ms BIGINT NOT NULL,
    circuit_state VARCHAR(32) NOT NULL,
    audit_checksum VARCHAR(64) NOT NULL,
    degraded_fallback_used BOOLEAN NOT NULL DEFAULT FALSE,
    latency_ms BIGINT NOT NULL DEFAULT 1,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL,
    CONSTRAINT uq_r43_f07_tenant_idem UNIQUE (tenant_id, idempotency_key)
);

CREATE INDEX IF NOT EXISTS idx_r43_f07_tenant_state
    ON rj_stirling_pdf_core_f07_state_f07 (tenant_id, state);

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_core_f07_audit_f07 (
    id VARCHAR(128) PRIMARY KEY,
    record_id VARCHAR(128) NOT NULL,
    tenant_id VARCHAR(128) NOT NULL,
    seq_no INT NOT NULL,
    transition_state VARCHAR(64) NOT NULL,
    prev_checksum VARCHAR(64) NOT NULL,
    entry_checksum VARCHAR(64) NOT NULL,
    event_type VARCHAR(128) NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
    CONSTRAINT fk_r43_f07_audit_record
        FOREIGN KEY (record_id)
        REFERENCES rj_stirling_pdf_core_f07_state_f07 (id)
        ON DELETE CASCADE
);

CREATE INDEX IF NOT EXISTS idx_r43_f07_audit_record_seq
    ON rj_stirling_pdf_core_f07_audit_f07 (record_id, seq_no);
