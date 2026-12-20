-- V43_16: Frozen v1.0 OpenAPI/gRPC & Typed Client SDKs (R43-F16)
CREATE TABLE IF NOT EXISTS rj_stirling_pdf_api_key_grants_f16 (
    id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(128) NOT NULL,
    idempotency_key VARCHAR(128) NOT NULL,
    client_name VARCHAR(128) NOT NULL,
    sdk_language VARCHAR(32) NOT NULL,
    api_version VARCHAR(32) NOT NULL,
    contract_sha256 VARCHAR(64) NOT NULL,
    grant_key_hash_sha256 VARCHAR(64) NOT NULL UNIQUE,
    scopes_json TEXT NOT NULL,
    status VARCHAR(32) NOT NULL,
    revoke_reason TEXT NULL,
    expires_at TIMESTAMP NOT NULL,
    payload_sha256 VARCHAR(64) NOT NULL,
    version BIGINT NOT NULL DEFAULT 1,
    created_by VARCHAR(128) NOT NULL,
    created_at TIMESTAMP NOT NULL,
    updated_at TIMESTAMP NOT NULL,
    CONSTRAINT uq_f16_tenant_idem UNIQUE (tenant_id, idempotency_key)
);

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_api_key_grant_events_f16 (
    event_id VARCHAR(64) PRIMARY KEY,
    grant_id VARCHAR(64) NOT NULL,
    tenant_id VARCHAR(128) NOT NULL,
    action VARCHAR(64) NOT NULL,
    actor_id VARCHAR(128) NOT NULL,
    detail TEXT NULL,
    recorded_at TIMESTAMP NOT NULL,
    CONSTRAINT fk_f16_event_grant FOREIGN KEY (grant_id)
        REFERENCES rj_stirling_pdf_api_key_grants_f16 (id) ON DELETE CASCADE
);

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_sdk_usage_f16 (
    usage_id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(128) NOT NULL,
    principal_id VARCHAR(128) NOT NULL,
    operation VARCHAR(64) NOT NULL,
    resource_id VARCHAR(64) NOT NULL,
    server_latency_ms BIGINT NOT NULL,
    status_code INTEGER NOT NULL,
    recorded_at TIMESTAMP NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_f16_tenant_status
    ON rj_stirling_pdf_api_key_grants_f16 (tenant_id, status);
CREATE INDEX IF NOT EXISTS idx_f16_usage_tenant
    ON rj_stirling_pdf_sdk_usage_f16 (tenant_id, recorded_at);
