CREATE TABLE IF NOT EXISTS rj_stirling_pdf_email_edge_messages_f26 (
    id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(128) NOT NULL,
    idempotency_key VARCHAR(128) NOT NULL,
    from_address VARCHAR(320) NOT NULL,
    to_address VARCHAR(320) NOT NULL,
    subject VARCHAR(255) NOT NULL,
    template_key VARCHAR(128) NOT NULL,
    body_text TEXT NOT NULL,
    message_sha256 VARCHAR(64) NOT NULL,
    reply_signature_hmac VARCHAR(64) NOT NULL,
    direction VARCHAR(16) NOT NULL DEFAULT 'OUTBOUND',
    status VARCHAR(32) NOT NULL DEFAULT 'QUEUED',
    degraded_mode BOOLEAN NOT NULL DEFAULT FALSE,
    payload_sha256 VARCHAR(64) NOT NULL,
    version BIGINT NOT NULL DEFAULT 1,
    created_by VARCHAR(128) NOT NULL,
    created_at TIMESTAMP NOT NULL,
    updated_at TIMESTAMP NOT NULL,
    UNIQUE (tenant_id, idempotency_key)
);

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_email_edge_events_f26 (
    event_id VARCHAR(64) PRIMARY KEY,
    message_id VARCHAR(64) NOT NULL,
    tenant_id VARCHAR(128) NOT NULL,
    event_type VARCHAR(128) NOT NULL,
    payload_json TEXT NOT NULL,
    created_at TIMESTAMP NOT NULL,
    CONSTRAINT fk_email_edge_events_msg_f26
        FOREIGN KEY (message_id) REFERENCES rj_stirling_pdf_email_edge_messages_f26(id)
        ON DELETE CASCADE
);

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_email_edge_usage_f26 (
    ledger_id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(128) NOT NULL,
    message_id VARCHAR(64) NOT NULL,
    action VARCHAR(64) NOT NULL,
    units INT NOT NULL DEFAULT 1,
    actor VARCHAR(128) NOT NULL,
    recorded_at TIMESTAMP NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_email_edge_tenant_status_f26
    ON rj_stirling_pdf_email_edge_messages_f26 (tenant_id, status);
CREATE INDEX IF NOT EXISTS idx_email_edge_usage_tenant_f26
    ON rj_stirling_pdf_email_edge_usage_f26 (tenant_id, recorded_at);
