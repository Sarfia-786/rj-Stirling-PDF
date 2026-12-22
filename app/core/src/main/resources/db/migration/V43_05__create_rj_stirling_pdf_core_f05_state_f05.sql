CREATE TABLE IF NOT EXISTS rj_stirling_pdf_core_f05_state_f05 (
    id VARCHAR(64) NOT NULL,
    tenant_id VARCHAR(128) NOT NULL,
    idempotency_key VARCHAR(128) NOT NULL,
    payload_sha256 VARCHAR(64) NOT NULL,
    state VARCHAR(32) NOT NULL,
    version BIGINT NOT NULL DEFAULT 1,
    bates_prefix VARCHAR(64),
    bates_start BIGINT,
    bates_end BIGINT,
    total_pages INT NOT NULL DEFAULT 0,
    output_sha256 VARCHAR(64),
    output_hmac VARCHAR(64),
    audit_checksum VARCHAR(64),
    degraded_fallback_used BOOLEAN NOT NULL DEFAULT FALSE,
    latency_ms BIGINT NOT NULL DEFAULT 0,
    watermark_text VARCHAR(256),
    actor_id VARCHAR(128),
    created_at TIMESTAMP NOT NULL,
    updated_at TIMESTAMP NOT NULL,
    PRIMARY KEY (id),
    CONSTRAINT uq_rj_f05_tenant_idempotency UNIQUE (tenant_id, idempotency_key)
);

CREATE INDEX IF NOT EXISTS idx_rj_f05_state_tenant_state
    ON rj_stirling_pdf_core_f05_state_f05 (tenant_id, state);

CREATE INDEX IF NOT EXISTS idx_rj_f05_state_tenant_created
    ON rj_stirling_pdf_core_f05_state_f05 (tenant_id, created_at);

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_core_f05_audit_f05 (
    audit_id VARCHAR(64) NOT NULL,
    job_id VARCHAR(64) NOT NULL,
    tenant_id VARCHAR(128) NOT NULL,
    event_type VARCHAR(128) NOT NULL,
    actor_id VARCHAR(128) NOT NULL,
    detail VARCHAR(1024),
    entry_sha256 VARCHAR(64) NOT NULL,
    occurred_at TIMESTAMP NOT NULL,
    PRIMARY KEY (audit_id),
    CONSTRAINT fk_rj_f05_audit_job
        FOREIGN KEY (job_id)
        REFERENCES rj_stirling_pdf_core_f05_state_f05 (id)
        ON DELETE CASCADE
);

CREATE INDEX IF NOT EXISTS idx_rj_f05_audit_job_occurred
    ON rj_stirling_pdf_core_f05_audit_f05 (job_id, occurred_at);
