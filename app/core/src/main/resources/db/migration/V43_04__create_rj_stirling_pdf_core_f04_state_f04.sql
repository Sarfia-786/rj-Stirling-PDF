CREATE TABLE IF NOT EXISTS rj_stirling_pdf_core_f04_state_f04 (
    id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(128) NOT NULL,
    idempotency_key VARCHAR(128) NOT NULL,
    payload_sha256 VARCHAR(64) NOT NULL,
    state VARCHAR(32) NOT NULL,
    version BIGINT NOT NULL,
    conformance_level VARCHAR(32) NOT NULL,
    compliant BOOLEAN NOT NULL,
    confidence_score DOUBLE PRECISION NOT NULL,
    findings_json TEXT NOT NULL,
    audit_checksum VARCHAR(64) NOT NULL,
    degraded_fallback_used BOOLEAN NOT NULL DEFAULT FALSE,
    latency_ms BIGINT NOT NULL,
    created_at TIMESTAMP NOT NULL,
    updated_at TIMESTAMP NOT NULL,
    CONSTRAINT uq_rj_f04_tenant_idempotency UNIQUE (tenant_id, idempotency_key)
);

CREATE INDEX IF NOT EXISTS idx_rj_f04_state_tenant_created
    ON rj_stirling_pdf_core_f04_state_f04 (tenant_id, created_at);

CREATE INDEX IF NOT EXISTS idx_rj_f04_state_tenant_state
    ON rj_stirling_pdf_core_f04_state_f04 (tenant_id, state);

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_core_f04_audit_f04 (
    audit_id VARCHAR(64) PRIMARY KEY,
    validation_id VARCHAR(64) NOT NULL,
    tenant_id VARCHAR(128) NOT NULL,
    sequence_num BIGINT NOT NULL,
    event_type VARCHAR(128) NOT NULL,
    actor_id VARCHAR(128) NOT NULL,
    previous_checksum VARCHAR(64) NOT NULL,
    entry_checksum VARCHAR(64) NOT NULL,
    details_json TEXT NOT NULL,
    created_at TIMESTAMP NOT NULL,
    CONSTRAINT fk_rj_f04_audit_state
        FOREIGN KEY (validation_id)
        REFERENCES rj_stirling_pdf_core_f04_state_f04 (id)
        ON DELETE CASCADE,
    CONSTRAINT uq_rj_f04_audit_seq UNIQUE (validation_id, sequence_num)
);

CREATE INDEX IF NOT EXISTS idx_rj_f04_audit_tenant_validation
    ON rj_stirling_pdf_core_f04_audit_f04 (tenant_id, validation_id);
