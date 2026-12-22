-- V43_18: R08 Zero-Knowledge E2EE Sensitive Vault Mode (R43-F18)
CREATE TABLE IF NOT EXISTS rj_stirling_pdf_security_audit_ledger_f18 (
    id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(128) NOT NULL,
    idempotency_key VARCHAR(128) NOT NULL,
    vault_name VARCHAR(128) NOT NULL,
    ciphertext_b64 TEXT NOT NULL,
    iv_b64 VARCHAR(64) NOT NULL,
    aad_tag VARCHAR(128) NOT NULL,
    key_fingerprint_sha256 VARCHAR(64) NOT NULL,
    ciphertext_sha256 VARCHAR(64) NOT NULL,
    chain_prev_hash VARCHAR(64) NOT NULL,
    chain_entry_hash VARCHAR(64) NOT NULL,
    rebac_tuples_json TEXT NOT NULL,
    degraded_mode BOOLEAN NOT NULL DEFAULT FALSE,
    payload_sha256 VARCHAR(64) NOT NULL,
    version BIGINT NOT NULL DEFAULT 1,
    created_by VARCHAR(128) NOT NULL,
    created_at TIMESTAMP NOT NULL,
    updated_at TIMESTAMP NOT NULL,
    CONSTRAINT uq_f18_tenant_idem UNIQUE (tenant_id, idempotency_key)
);

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_e2ee_rebac_tuples_f18 (
    tuple_id VARCHAR(64) PRIMARY KEY,
    vault_id VARCHAR(64) NOT NULL,
    tenant_id VARCHAR(128) NOT NULL,
    subject_id VARCHAR(128) NOT NULL,
    relation VARCHAR(32) NOT NULL,
    recorded_at TIMESTAMP NOT NULL,
    CONSTRAINT fk_f18_tuple_vault FOREIGN KEY (vault_id)
        REFERENCES rj_stirling_pdf_security_audit_ledger_f18 (id) ON DELETE CASCADE
);

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_e2ee_usage_f18 (
    usage_id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(128) NOT NULL,
    principal_id VARCHAR(128) NOT NULL,
    operation VARCHAR(64) NOT NULL,
    resource_id VARCHAR(64) NOT NULL,
    server_latency_ms BIGINT NOT NULL,
    status_code INTEGER NOT NULL,
    recorded_at TIMESTAMP NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_f18_tenant_vault
    ON rj_stirling_pdf_security_audit_ledger_f18 (tenant_id, vault_name);
CREATE INDEX IF NOT EXISTS idx_f18_usage_tenant
    ON rj_stirling_pdf_e2ee_usage_f18 (tenant_id, recorded_at);
