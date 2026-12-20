CREATE TABLE IF NOT EXISTS rj_stirling_pdf_core_f02_state_f02 (
    id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(128) NOT NULL,
    idempotency_key VARCHAR(255) NOT NULL,
    payload_sha256 VARCHAR(64) NOT NULL,
    state VARCHAR(32) NOT NULL,
    version BIGINT NOT NULL DEFAULT 1,
    pages_processed INT NOT NULL DEFAULT 0,
    pii_entities_redacted INT NOT NULL DEFAULT 0,
    redacted_text_sha256 VARCHAR(64) NOT NULL,
    output_hmac VARCHAR(64) NOT NULL,
    audit_checksum VARCHAR(64) NOT NULL,
    cache_hit BOOLEAN NOT NULL DEFAULT FALSE,
    degraded_fallback_used BOOLEAN NOT NULL DEFAULT FALSE,
    latency_ms BIGINT NOT NULL DEFAULT 0,
    findings_json TEXT NOT NULL,
    created_at TIMESTAMP NOT NULL,
    updated_at TIMESTAMP NOT NULL,
    CONSTRAINT uq_r43_f02_tenant_idem UNIQUE (tenant_id, idempotency_key)
);

CREATE INDEX IF NOT EXISTS idx_r43_f02_tenant_state
    ON rj_stirling_pdf_core_f02_state_f02 (tenant_id, state);

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_core_f02_audit_f02 (
    id VARCHAR(64) PRIMARY KEY,
    record_id VARCHAR(64) NOT NULL,
    tenant_id VARCHAR(128) NOT NULL,
    seq_no INT NOT NULL,
    transition_state VARCHAR(32) NOT NULL,
    prev_checksum VARCHAR(64) NOT NULL,
    entry_checksum VARCHAR(64) NOT NULL,
    event_type VARCHAR(128) NOT NULL,
    created_at TIMESTAMP NOT NULL,
    CONSTRAINT fk_r43_f02_audit_record
        FOREIGN KEY (record_id)
        REFERENCES rj_stirling_pdf_core_f02_state_f02 (id)
        ON DELETE CASCADE
);
