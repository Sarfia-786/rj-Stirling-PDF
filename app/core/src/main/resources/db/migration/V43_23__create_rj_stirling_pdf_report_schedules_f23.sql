-- V43_23: R37 Embedded Analytics & Executive Dashboards (R43-F23)
CREATE TABLE IF NOT EXISTS rj_stirling_pdf_report_schedules_f23 (
    id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(128) NOT NULL,
    idempotency_key VARCHAR(128) NOT NULL,
    dashboard_key VARCHAR(128) NOT NULL,
    title VARCHAR(256) NOT NULL,
    cron_schedule VARCHAR(64) NOT NULL,
    widget_count INTEGER NOT NULL,
    ttl_minutes INTEGER NOT NULL,
    status VARCHAR(32) NOT NULL,
    last_embed_jti VARCHAR(64) NULL,
    payload_sha256 VARCHAR(64) NOT NULL,
    version BIGINT NOT NULL DEFAULT 1,
    created_by VARCHAR(128) NOT NULL,
    created_at TIMESTAMP NOT NULL,
    updated_at TIMESTAMP NOT NULL,
    CONSTRAINT uq_f23_tenant_idem UNIQUE (tenant_id, idempotency_key)
);

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_report_embed_tokens_f23 (
    jti VARCHAR(64) PRIMARY KEY,
    schedule_id VARCHAR(64) NOT NULL,
    tenant_id VARCHAR(128) NOT NULL,
    subject_id VARCHAR(128) NOT NULL,
    expires_at TIMESTAMP NOT NULL,
    token_sha256 VARCHAR(64) NOT NULL,
    issued_at TIMESTAMP NOT NULL,
    CONSTRAINT fk_f23_token_schedule FOREIGN KEY (schedule_id)
        REFERENCES rj_stirling_pdf_report_schedules_f23 (id) ON DELETE CASCADE
);

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_report_usage_f23 (
    usage_id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(128) NOT NULL,
    principal_id VARCHAR(128) NOT NULL,
    operation VARCHAR(64) NOT NULL,
    resource_id VARCHAR(64) NOT NULL,
    server_latency_ms BIGINT NOT NULL,
    status_code INTEGER NOT NULL,
    recorded_at TIMESTAMP NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_f23_tenant_status
    ON rj_stirling_pdf_report_schedules_f23 (tenant_id, status);
CREATE INDEX IF NOT EXISTS idx_f23_usage_tenant
    ON rj_stirling_pdf_report_usage_f23 (tenant_id, recorded_at);
