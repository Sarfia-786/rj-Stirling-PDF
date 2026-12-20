-- R43-F27: SSO (SAML/OIDC), SCIM & Immutable Hash-Chained Audit Log
-- Compatible with PostgreSQL and H2 (PostgreSQL compatibility mode)

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_sso_scim_connections_f27 (
    id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(128) NOT NULL,
    idempotency_key VARCHAR(128) NOT NULL,
    provider_type VARCHAR(16) NOT NULL,
    issuer_url VARCHAR(1024) NOT NULL,
    client_id VARCHAR(256) NOT NULL,
    scim_enabled BOOLEAN NOT NULL DEFAULT FALSE,
    role_mapping_json TEXT NOT NULL,
    status VARCHAR(32) NOT NULL DEFAULT 'ACTIVE',
    payload_sha256 VARCHAR(64) NOT NULL,
    version BIGINT NOT NULL DEFAULT 1,
    created_by VARCHAR(128) NOT NULL,
    created_at TIMESTAMP NOT NULL,
    updated_at TIMESTAMP NOT NULL,
    CONSTRAINT uq_r27_sso_tenant_idempotency UNIQUE (tenant_id, idempotency_key)
);

CREATE INDEX IF NOT EXISTS idx_r27_sso_connections_tenant
    ON rj_stirling_pdf_sso_scim_connections_f27 (tenant_id, created_at DESC);

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_sso_audit_log_f27 (
    id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(128) NOT NULL,
    sequence_num BIGINT NOT NULL,
    connection_id VARCHAR(64),
    action VARCHAR(64) NOT NULL,
    actor VARCHAR(128) NOT NULL,
    details_json TEXT NOT NULL,
    prev_hash VARCHAR(64) NOT NULL,
    entry_hash VARCHAR(64) NOT NULL,
    created_at TIMESTAMP NOT NULL,
    CONSTRAINT uq_r27_sso_audit_tenant_seq UNIQUE (tenant_id, sequence_num)
);

CREATE INDEX IF NOT EXISTS idx_r27_sso_audit_tenant_seq
    ON rj_stirling_pdf_sso_audit_log_f27 (tenant_id, sequence_num ASC);
