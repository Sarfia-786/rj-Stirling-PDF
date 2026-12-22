-- R43-F61: R03 CloudEvents & Webhook Pipeline
-- PostgreSQL & H2 compatible migration

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_webhook_pipelines_f61 (
    id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(128) NOT NULL,
    idempotency_key VARCHAR(128) NOT NULL,
    subscription_name VARCHAR(200) NOT NULL,
    target_url VARCHAR(512) NOT NULL,
    event_filter VARCHAR(32) NOT NULL,
    max_retries INTEGER NOT NULL,
    timeout_ms INTEGER NOT NULL,
    signing_secret_hmac VARCHAR(64) NOT NULL,
    status VARCHAR(32) NOT NULL,
    payload_sha256 VARCHAR(64) NOT NULL,
    version BIGINT NOT NULL DEFAULT 1,
    created_by VARCHAR(128) NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL,
    CONSTRAINT uq_rj_stirling_pdf_wh_f61_tenant_idem UNIQUE (tenant_id, idempotency_key),
    CONSTRAINT chk_rj_stirling_pdf_wh_f61_filter CHECK (
        event_filter = 'ALL'
        OR event_filter = 'JOB_COMPLETED'
        OR event_filter = 'JOB_FAILED'
        OR event_filter = 'POLICY_CHANGED'
    ),
    CONSTRAINT chk_rj_stirling_pdf_wh_f61_retries CHECK (
        max_retries >= 0 AND max_retries <= 10
    ),
    CONSTRAINT chk_rj_stirling_pdf_wh_f61_timeout CHECK (
        timeout_ms >= 500 AND timeout_ms <= 30000
    ),
    CONSTRAINT chk_rj_stirling_pdf_wh_f61_status CHECK (
        status = 'ACTIVE' OR status = 'PAUSED' OR status = 'DISABLED'
    )
);

CREATE INDEX IF NOT EXISTS idx_rj_stirling_pdf_wh_f61_tenant_status
    ON rj_stirling_pdf_webhook_pipelines_f61 (tenant_id, status, updated_at DESC);

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_webhook_usage_f61 (
    id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(128) NOT NULL,
    subscription_id VARCHAR(64),
    operation VARCHAR(64) NOT NULL,
    actor_id VARCHAR(128) NOT NULL,
    idempotency_key VARCHAR(128),
    max_retries INTEGER NOT NULL DEFAULT 3,
    http_status INTEGER NOT NULL,
    event_type VARCHAR(160) NOT NULL,
    correlation_id VARCHAR(128) NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
    CONSTRAINT fk_rj_stirling_pdf_wh_usage_f61_sub
        FOREIGN KEY (subscription_id)
        REFERENCES rj_stirling_pdf_webhook_pipelines_f61 (id)
        ON DELETE CASCADE
);

CREATE INDEX IF NOT EXISTS idx_rj_stirling_pdf_wh_usage_f61_tenant_created
    ON rj_stirling_pdf_webhook_usage_f61 (tenant_id, created_at DESC);
