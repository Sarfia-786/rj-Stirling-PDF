-- R43-F43: Browser WASM+OPFS Zero-Upload Mode (Part of #6)
-- Uses ANSI OR syntax in CHECK constraints for H2 2.4.240 compatibility.

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_wasm_opfs_policies_f43 (
    id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(128) NOT NULL,
    idempotency_key VARCHAR(128) NOT NULL,
    policy_name VARCHAR(128) NOT NULL,
    wasm_module_sha256 CHAR(64) NOT NULL,
    opfs_quota_mb INT NOT NULL CHECK (opfs_quota_mb >= 32 AND opfs_quota_mb <= 4096),
    isolation_mode VARCHAR(32) NOT NULL CHECK (
        isolation_mode = 'COOP_COEP_STRICT'
        OR isolation_mode = 'SANDBOX_WORKER'
        OR isolation_mode = 'EPHEMERAL_RAM'
    ),
    zero_upload_enforced BOOLEAN NOT NULL,
    allowed_ops_json TEXT NOT NULL,
    policy_hmac CHAR(64) NOT NULL,
    status VARCHAR(32) NOT NULL CHECK (
        status = 'ACTIVE'
        OR status = 'PAUSED'
        OR status = 'REVOKED'
    ),
    payload_sha256 CHAR(64) NOT NULL,
    version BIGINT NOT NULL,
    created_by VARCHAR(128) NOT NULL,
    created_at TIMESTAMP NOT NULL,
    updated_at TIMESTAMP NOT NULL,
    CONSTRAINT uq_rj_wasm_opfs_tenant_idem_f43 UNIQUE (tenant_id, idempotency_key)
);

CREATE INDEX IF NOT EXISTS idx_rj_wasm_opfs_tenant_status_f43
    ON rj_stirling_pdf_wasm_opfs_policies_f43 (tenant_id, status, updated_at);

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_wasm_opfs_usage_f43 (
    id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(128) NOT NULL,
    policy_id VARCHAR(64) NOT NULL,
    operation VARCHAR(64) NOT NULL,
    actor_id VARCHAR(128) NOT NULL,
    idempotency_key VARCHAR(128),
    opfs_quota_mb INT NOT NULL,
    http_status INT NOT NULL,
    event_type VARCHAR(128) NOT NULL,
    correlation_id VARCHAR(128) NOT NULL,
    created_at TIMESTAMP NOT NULL,
    CONSTRAINT fk_rj_wasm_opfs_usage_policy_f43
        FOREIGN KEY (policy_id) REFERENCES rj_stirling_pdf_wasm_opfs_policies_f43 (id)
        ON DELETE CASCADE
);

CREATE INDEX IF NOT EXISTS idx_rj_wasm_opfs_usage_tenant_ts_f43
    ON rj_stirling_pdf_wasm_opfs_usage_f43 (tenant_id, created_at);
