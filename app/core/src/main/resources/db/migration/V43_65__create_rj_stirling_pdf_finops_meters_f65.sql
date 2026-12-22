-- R43-F65: R07 Usage Metering & FinOps Telemetry
-- PostgreSQL & H2 compatible migration

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_finops_meters_f65 (
    id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(128) NOT NULL,
    idempotency_key VARCHAR(128) NOT NULL,
    budget_name VARCHAR(200) NOT NULL,
    cost_center VARCHAR(128) NOT NULL,
    meter_dimension VARCHAR(32) NOT NULL,
    monthly_quota_units BIGINT NOT NULL,
    alert_threshold_pct INTEGER NOT NULL,
    telemetry_hmac VARCHAR(64) NOT NULL,
    status VARCHAR(32) NOT NULL,
    payload_sha256 VARCHAR(64) NOT NULL,
    version BIGINT NOT NULL DEFAULT 1,
    created_by VARCHAR(128) NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL,
    CONSTRAINT uq_rj_stirling_pdf_finops_f65_tenant_idem UNIQUE (tenant_id, idempotency_key),
    CONSTRAINT chk_rj_stirling_pdf_finops_f65_dim CHECK (
        meter_dimension = 'PAGES_PROCESSED'
        OR meter_dimension = 'OCR_SECONDS'
        OR meter_dimension = 'STORAGE_GB_MONTH'
        OR meter_dimension = 'API_CALLS'
    ),
    CONSTRAINT chk_rj_stirling_pdf_finops_f65_quota CHECK (
        monthly_quota_units >= 1 AND monthly_quota_units <= 100000000
    ),
    CONSTRAINT chk_rj_stirling_pdf_finops_f65_alert CHECK (
        alert_threshold_pct >= 10 AND alert_threshold_pct <= 100
    ),
    CONSTRAINT chk_rj_stirling_pdf_finops_f65_status CHECK (
        status = 'ACTIVE' OR status = 'THROTTLED' OR status = 'EXCEEDED' OR status = 'ARCHIVED'
    )
);

CREATE INDEX IF NOT EXISTS idx_rj_stirling_pdf_finops_f65_tenant_status
    ON rj_stirling_pdf_finops_meters_f65 (tenant_id, status, updated_at DESC);

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_finops_usage_f65 (
    id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(128) NOT NULL,
    meter_id VARCHAR(64),
    operation VARCHAR(64) NOT NULL,
    actor_id VARCHAR(128) NOT NULL,
    idempotency_key VARCHAR(128),
    monthly_quota_units BIGINT NOT NULL DEFAULT 0,
    http_status INTEGER NOT NULL,
    event_type VARCHAR(160) NOT NULL,
    correlation_id VARCHAR(128) NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
    CONSTRAINT fk_rj_stirling_pdf_finops_usage_f65_meter
        FOREIGN KEY (meter_id)
        REFERENCES rj_stirling_pdf_finops_meters_f65 (id)
        ON DELETE CASCADE
);

CREATE INDEX IF NOT EXISTS idx_rj_stirling_pdf_finops_usage_f65_tenant_created
    ON rj_stirling_pdf_finops_usage_f65 (tenant_id, created_at DESC);
