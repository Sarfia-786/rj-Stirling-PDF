-- R43-F13: R03 CloudEvents & Durable Workflow Bridge (Part of #5)
-- Primary outbox state, cascading delivery attempts, and immutable usage ledger.

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_cloudevents_outbox_f13 (
    id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(128) NOT NULL,
    idempotency_key VARCHAR(128) NOT NULL,
    event_type VARCHAR(255) NOT NULL,
    source VARCHAR(255) NOT NULL,
    subject VARCHAR(255),
    target_url VARCHAR(1024) NOT NULL,
    payload_json TEXT NOT NULL,
    payload_sha256 VARCHAR(64) NOT NULL,
    hmac_signature VARCHAR(128) NOT NULL,
    status VARCHAR(32) NOT NULL,
    attempt_count INT NOT NULL DEFAULT 0,
    next_retry_at TIMESTAMP WITH TIME ZONE,
    version BIGINT NOT NULL DEFAULT 1,
    degraded_mode BOOLEAN NOT NULL DEFAULT FALSE,
    created_by VARCHAR(128) NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL,
    CONSTRAINT uq_r03_outbox_tenant_idem_f13 UNIQUE (tenant_id, idempotency_key)
);

CREATE INDEX IF NOT EXISTS idx_r03_outbox_tenant_status_f13
    ON rj_stirling_pdf_cloudevents_outbox_f13 (tenant_id, status, updated_at);

CREATE INDEX IF NOT EXISTS idx_r03_outbox_tenant_retry_f13
    ON rj_stirling_pdf_cloudevents_outbox_f13 (tenant_id, next_retry_at);

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_cloudevents_deliveries_f13 (
    id VARCHAR(64) PRIMARY KEY,
    outbox_id VARCHAR(64) NOT NULL,
    tenant_id VARCHAR(128) NOT NULL,
    attempt_number INT NOT NULL,
    http_status INT,
    outcome VARCHAR(32) NOT NULL,
    latency_ms BIGINT NOT NULL DEFAULT 0,
    error_message TEXT,
    attempted_by VARCHAR(128) NOT NULL,
    attempted_at TIMESTAMP WITH TIME ZONE NOT NULL,
    CONSTRAINT fk_r03_deliveries_outbox_f13
        FOREIGN KEY (outbox_id)
        REFERENCES rj_stirling_pdf_cloudevents_outbox_f13 (id)
        ON DELETE CASCADE
);

CREATE INDEX IF NOT EXISTS idx_r03_deliveries_outbox_f13
    ON rj_stirling_pdf_cloudevents_deliveries_f13 (outbox_id, attempt_number);

CREATE INDEX IF NOT EXISTS idx_r03_deliveries_tenant_f13
    ON rj_stirling_pdf_cloudevents_deliveries_f13 (tenant_id, attempted_at);

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_cloudevents_usage_f13 (
    id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(128) NOT NULL,
    principal_id VARCHAR(128) NOT NULL,
    operation VARCHAR(64) NOT NULL,
    outbox_id VARCHAR(64),
    status_code INT NOT NULL,
    latency_ms BIGINT NOT NULL DEFAULT 0,
    payload_bytes INT NOT NULL DEFAULT 0,
    degraded_mode BOOLEAN NOT NULL DEFAULT FALSE,
    correlation_id VARCHAR(128),
    recorded_at TIMESTAMP WITH TIME ZONE NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_r03_usage_tenant_recorded_f13
    ON rj_stirling_pdf_cloudevents_usage_f13 (tenant_id, recorded_at);
