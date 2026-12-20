-- R43-F34: Offline-First Responsive PWA & Push Alerts
-- PostgreSQL & H2 (PostgreSQL compatibility mode) migration

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_pwa_subscriptions_f34 (
    id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(128) NOT NULL,
    idempotency_key VARCHAR(128) NOT NULL,
    device_id VARCHAR(128) NOT NULL,
    endpoint_url VARCHAR(2048) NOT NULL,
    vapid_key_sha256 VARCHAR(64) NOT NULL,
    cache_strategy VARCHAR(32) NOT NULL,
    offline_quota_mb INTEGER NOT NULL,
    alert_channels_json TEXT NOT NULL,
    status VARCHAR(32) NOT NULL,
    payload_sha256 VARCHAR(64) NOT NULL,
    version BIGINT NOT NULL DEFAULT 1,
    created_by VARCHAR(128) NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL,
    CONSTRAINT uq_rj_stirling_pdf_pwa_sub_f34_tenant_idem UNIQUE (tenant_id, idempotency_key),
    CONSTRAINT chk_rj_stirling_pdf_pwa_sub_f34_strategy CHECK (
        cache_strategy = 'CACHE_FIRST' OR cache_strategy = 'NETWORK_FIRST' OR cache_strategy = 'STALE_WHILE_REVALIDATE'
    ),
    CONSTRAINT chk_rj_stirling_pdf_pwa_sub_f34_quota CHECK (
        offline_quota_mb >= 10 AND offline_quota_mb <= 2048
    ),
    CONSTRAINT chk_rj_stirling_pdf_pwa_sub_f34_status CHECK (
        status = 'ACTIVE' OR status = 'PAUSED' OR status = 'REVOKED'
    )
);

CREATE INDEX IF NOT EXISTS idx_rj_stirling_pdf_pwa_sub_f34_tenant_status
    ON rj_stirling_pdf_pwa_subscriptions_f34 (tenant_id, status, updated_at DESC);

CREATE INDEX IF NOT EXISTS idx_rj_stirling_pdf_pwa_sub_f34_tenant_device
    ON rj_stirling_pdf_pwa_subscriptions_f34 (tenant_id, device_id);

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_pwa_usage_f34 (
    id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(128) NOT NULL,
    subscription_id VARCHAR(64),
    operation VARCHAR(64) NOT NULL,
    actor_id VARCHAR(128) NOT NULL,
    idempotency_key VARCHAR(128),
    offline_quota_mb INTEGER NOT NULL DEFAULT 0,
    http_status INTEGER NOT NULL,
    event_type VARCHAR(160) NOT NULL,
    correlation_id VARCHAR(128) NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_rj_stirling_pdf_pwa_usage_f34_tenant_created
    ON rj_stirling_pdf_pwa_usage_f34 (tenant_id, created_at DESC);

CREATE INDEX IF NOT EXISTS idx_rj_stirling_pdf_pwa_usage_f34_sub
    ON rj_stirling_pdf_pwa_usage_f34 (subscription_id);
