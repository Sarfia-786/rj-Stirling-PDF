CREATE TABLE IF NOT EXISTS rj_stirling_pdf_core_f03_state_f03 (
    id VARCHAR(128) PRIMARY KEY,
    tenant_id VARCHAR(128) NOT NULL,
    idempotency_key VARCHAR(256) NOT NULL,
    payload_sha256 VARCHAR(64) NOT NULL,
    state VARCHAR(32) NOT NULL,
    version BIGINT NOT NULL,
    lamport_clock BIGINT NOT NULL,
    dag_json TEXT NOT NULL,
    snapshot_json TEXT,
    audit_checksum VARCHAR(64) NOT NULL,
    degraded_fallback_used BOOLEAN NOT NULL DEFAULT FALSE,
    latency_ms BIGINT NOT NULL DEFAULT 0,
    deleted_at TIMESTAMP,
    created_at TIMESTAMP NOT NULL,
    updated_at TIMESTAMP NOT NULL,
    CONSTRAINT uq_rj_f03_tenant_idempotency UNIQUE (tenant_id, idempotency_key)
);

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_core_f03_audit_f03 (
    id VARCHAR(128) PRIMARY KEY,
    record_id VARCHAR(128) NOT NULL,
    tenant_id VARCHAR(128) NOT NULL,
    seq_no BIGINT NOT NULL,
    transition_state VARCHAR(64) NOT NULL,
    prev_checksum VARCHAR(64) NOT NULL,
    entry_checksum VARCHAR(64) NOT NULL,
    created_at TIMESTAMP NOT NULL,
    CONSTRAINT fk_rj_f03_audit_record
        FOREIGN KEY (record_id)
        REFERENCES rj_stirling_pdf_core_f03_state_f03 (id)
        ON DELETE CASCADE,
    CONSTRAINT uq_rj_f03_audit_record_seq UNIQUE (record_id, seq_no)
);

CREATE INDEX IF NOT EXISTS idx_rj_f03_state_tenant_state
    ON rj_stirling_pdf_core_f03_state_f03 (tenant_id, state);

CREATE INDEX IF NOT EXISTS idx_rj_f03_state_tenant_updated
    ON rj_stirling_pdf_core_f03_state_f03 (tenant_id, updated_at);

CREATE INDEX IF NOT EXISTS idx_rj_f03_audit_record_seq
    ON rj_stirling_pdf_core_f03_audit_f03 (record_id, seq_no);

CREATE INDEX IF NOT EXISTS idx_rj_f03_audit_tenant
    ON rj_stirling_pdf_core_f03_audit_f03 (tenant_id);
