-- R43-F38: Standalone Web Application
-- PostgreSQL & H2 (PostgreSQL compatibility mode) migration

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_web_apps_f38 (
    id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(128) NOT NULL,
    idempotency_key VARCHAR(128) NOT NULL,
    app_slug VARCHAR(128) NOT NULL,
    custom_origin VARCHAR(2048) NOT NULL,
    bundle_version VARCHAR(64) NOT NULL,
    theme_mode VARCHAR(32) NOT NULL,
    csp_policy_sha256 VARCHAR(64) NOT NULL,
    enabled_modules_json TEXT NOT NULL,
    status VARCHAR(32) NOT NULL,
    payload_sha256 VARCHAR(64) NOT NULL,
    version BIGINT NOT NULL DEFAULT 1,
    created_by VARCHAR(128) NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL,
    CONSTRAINT uq_rj_stirling_pdf_web_apps_f38_tenant_idem UNIQUE (tenant_id, idempotency_key),
    CONSTRAINT chk_rj_stirling_pdf_web_apps_f38_theme CHECK (
        theme_mode = 'LIGHT' OR theme_mode = 'DARK' OR theme_mode = 'SYSTEM'
    ),
    CONSTRAINT chk_rj_stirling_pdf_web_apps_f38_status CHECK (
        status = 'ACTIVE' OR status = 'MAINTENANCE' OR status = 'ARCHIVED'
    )
);

CREATE INDEX IF NOT EXISTS idx_rj_stirling_pdf_web_apps_f38_tenant_status
    ON rj_stirling_pdf_web_apps_f38 (tenant_id, status, updated_at DESC);

CREATE INDEX IF NOT EXISTS idx_rj_stirling_pdf_web_apps_f38_tenant_slug
    ON rj_stirling_pdf_web_apps_f38 (tenant_id, app_slug);

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_web_app_usage_f38 (
    id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(128) NOT NULL,
    web_app_id VARCHAR(64),
    operation VARCHAR(64) NOT NULL,
    actor_id VARCHAR(128) NOT NULL,
    idempotency_key VARCHAR(128),
    http_status INTEGER NOT NULL,
    event_type VARCHAR(160) NOT NULL,
    correlation_id VARCHAR(128) NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_rj_stirling_pdf_web_app_usage_f38_tenant_created
    ON rj_stirling_pdf_web_app_usage_f38 (tenant_id, created_at DESC);

CREATE INDEX IF NOT EXISTS idx_rj_stirling_pdf_web_app_usage_f38_app_id
    ON rj_stirling_pdf_web_app_usage_f38 (web_app_id);
