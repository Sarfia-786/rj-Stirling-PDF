-- R43-F39: Standalone Desktop Application release registry & immutable usage ledger.
-- Uses ANSI OR predicates in CHECK constraints for full H2 2.4.240 and PostgreSQL compatibility.

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_desktop_releases_f39 (
    id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(128) NOT NULL,
    idempotency_key VARCHAR(128) NOT NULL,
    platform_target VARCHAR(32) NOT NULL CHECK (
        platform_target = 'MACOS_ARM64'
        OR platform_target = 'MACOS_X64'
        OR platform_target = 'WINDOWS_X64'
        OR platform_target = 'LINUX_APPIMAGE'
        OR platform_target = 'LINUX_DEB'
    ),
    release_channel VARCHAR(16) NOT NULL CHECK (
        release_channel = 'STABLE'
        OR release_channel = 'BETA'
        OR release_channel = 'CANARY'
    ),
    semver VARCHAR(64) NOT NULL,
    min_os_version VARCHAR(64) NOT NULL,
    artifact_url VARCHAR(1024) NOT NULL,
    artifact_sha256 CHAR(64) NOT NULL,
    signature_hmac CHAR(64) NOT NULL,
    status VARCHAR(16) NOT NULL CHECK (
        status = 'PUBLISHED'
        OR status = 'STAGED'
        OR status = 'REVOKED'
    ),
    payload_sha256 CHAR(64) NOT NULL,
    version BIGINT NOT NULL DEFAULT 1,
    created_by VARCHAR(128) NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL,
    CONSTRAINT uq_r39_desktop_tenant_idem UNIQUE (tenant_id, idempotency_key)
);

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_desktop_usage_f39 (
    id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(128) NOT NULL,
    release_id VARCHAR(64),
    operation VARCHAR(64) NOT NULL,
    actor_id VARCHAR(128) NOT NULL,
    idempotency_key VARCHAR(128),
    http_status INT NOT NULL,
    event_type VARCHAR(128) NOT NULL,
    correlation_id VARCHAR(128) NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_r39_desktop_tenant_status_updated
    ON rj_stirling_pdf_desktop_releases_f39 (tenant_id, status, updated_at DESC);

CREATE INDEX IF NOT EXISTS idx_r39_desktop_tenant_platform_channel
    ON rj_stirling_pdf_desktop_releases_f39 (tenant_id, platform_target, release_channel);

CREATE INDEX IF NOT EXISTS idx_r39_desktop_usage_tenant_created
    ON rj_stirling_pdf_desktop_usage_f39 (tenant_id, created_at DESC);
