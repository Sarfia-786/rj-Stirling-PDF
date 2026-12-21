CREATE TABLE IF NOT EXISTS rj_stirling_pdf_core_f01_queue_f01 (
    id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(128) NOT NULL,
    idempotency_key VARCHAR(255) NOT NULL,
    request_fingerprint VARCHAR(128) NOT NULL,
    request_json TEXT,
    state VARCHAR(16) NOT NULL,
    lease_id VARCHAR(36),
    lease_until TIMESTAMP,
    result_id VARCHAR(64),
    error_code VARCHAR(64),
    created_at TIMESTAMP NOT NULL,
    updated_at TIMESTAMP NOT NULL,
    CONSTRAINT uq_r43_f01_queue_tenant_idem UNIQUE (tenant_id, idempotency_key),
    CONSTRAINT ck_r43_f01_queue_state CHECK (state IN ('QUEUED', 'RUNNING', 'COMPLETED', 'FAILED'))
);

CREATE INDEX IF NOT EXISTS idx_r43_f01_queue_claim
    ON rj_stirling_pdf_core_f01_queue_f01 (state, lease_until, created_at);
