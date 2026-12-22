CREATE TABLE IF NOT EXISTS rj_stirling_pdf_helm_bundles_f31 (
    id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(128) NOT NULL,
    idempotency_key VARCHAR(128) NOT NULL,
    release_name VARCHAR(128) NOT NULL,
    chart_version VARCHAR(32) NOT NULL,
    image_digest VARCHAR(80) NOT NULL,
    air_gapped BOOLEAN NOT NULL DEFAULT TRUE,
    registry_mirror VARCHAR(255) NOT NULL,
    bundle_sha256 VARCHAR(64) NOT NULL,
    status VARCHAR(32) NOT NULL DEFAULT 'VALIDATED',
    payload_sha256 VARCHAR(64) NOT NULL,
    version BIGINT NOT NULL DEFAULT 1,
    created_by VARCHAR(128) NOT NULL,
    created_at TIMESTAMP NOT NULL,
    updated_at TIMESTAMP NOT NULL,
    UNIQUE (tenant_id, idempotency_key)
);

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_helm_usage_f31 (
    ledger_id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(128) NOT NULL,
    bundle_id VARCHAR(64) NOT NULL,
    action VARCHAR(64) NOT NULL,
    units INT NOT NULL DEFAULT 1,
    actor VARCHAR(128) NOT NULL,
    recorded_at TIMESTAMP NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_helm_bundles_tenant_f31
    ON rj_stirling_pdf_helm_bundles_f31 (tenant_id, release_name);
