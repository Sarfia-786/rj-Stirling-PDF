CREATE TABLE IF NOT EXISTS platform_session_revocations (
    tenant_id VARCHAR(128) NOT NULL,
    token_id VARCHAR(64) NOT NULL,
    expires_epoch BIGINT NOT NULL,
    PRIMARY KEY (tenant_id, token_id)
);

CREATE INDEX IF NOT EXISTS idx_platform_session_expiry
    ON platform_session_revocations (expires_epoch);
