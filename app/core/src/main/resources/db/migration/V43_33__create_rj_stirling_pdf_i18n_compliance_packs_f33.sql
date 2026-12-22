-- R43-F33: Full i18n, RTL & Regional Compliance Pack schema
-- Production tables for tenant-isolated i18n compliance packs and immutable usage ledger.

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_i18n_compliance_packs_f33 (
    id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(128) NOT NULL,
    idempotency_key VARCHAR(255) NOT NULL,
    locale VARCHAR(32) NOT NULL,
    direction VARCHAR(8) NOT NULL,
    compliance_regime VARCHAR(32) NOT NULL,
    residency_region VARCHAR(64) NOT NULL,
    retention_days INTEGER NOT NULL,
    bundle_sha256 VARCHAR(64) NOT NULL,
    status VARCHAR(32) NOT NULL,
    payload_sha256 VARCHAR(64) NOT NULL,
    version BIGINT NOT NULL DEFAULT 1,
    created_by VARCHAR(128) NOT NULL,
    created_at TIMESTAMP NOT NULL,
    updated_at TIMESTAMP NOT NULL,
    CONSTRAINT uq_r33_i18n_packs_tenant_idem UNIQUE (tenant_id, idempotency_key)
);

CREATE INDEX IF NOT EXISTS idx_r33_i18n_packs_tenant_status
    ON rj_stirling_pdf_i18n_compliance_packs_f33 (tenant_id, status);

CREATE INDEX IF NOT EXISTS idx_r33_i18n_packs_tenant_locale
    ON rj_stirling_pdf_i18n_compliance_packs_f33 (tenant_id, locale);

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_i18n_compliance_usage_f33 (
    id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(128) NOT NULL,
    pack_id VARCHAR(64),
    operation VARCHAR(64) NOT NULL,
    actor_id VARCHAR(128) NOT NULL,
    locale VARCHAR(32),
    compliance_regime VARCHAR(32),
    units INTEGER NOT NULL DEFAULT 1,
    event_id VARCHAR(64) NOT NULL,
    created_at TIMESTAMP NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_r33_i18n_usage_tenant_created
    ON rj_stirling_pdf_i18n_compliance_usage_f33 (tenant_id, created_at);
