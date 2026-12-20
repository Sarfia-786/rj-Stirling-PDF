-- V43_00: Production API key registry for PlatformTokenCodec (SHA-256 key_hash only, zero plaintext keys)
CREATE TABLE IF NOT EXISTS platform_api_keys (
    key_id VARCHAR(64) PRIMARY KEY,
    key_hash VARCHAR(64) NOT NULL UNIQUE,
    tenant_id VARCHAR(128) NOT NULL,
    principal_id VARCHAR(128) NOT NULL,
    roles_json TEXT NOT NULL,
    issued_at TIMESTAMP NOT NULL,
    expires_at TIMESTAMP NOT NULL,
    revoked_at TIMESTAMP NULL
);

CREATE INDEX IF NOT EXISTS idx_platform_api_keys_tenant
    ON platform_api_keys (tenant_id, expires_at);
