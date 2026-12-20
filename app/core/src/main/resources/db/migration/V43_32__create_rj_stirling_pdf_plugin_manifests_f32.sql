-- R43-F32: Sandboxed Plugin & Marketplace Hook Runtime
-- Creates tenant-scoped plugin manifest table and immutable usage ledger.

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_plugin_manifests_f32 (
    id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(128) NOT NULL,
    idempotency_key VARCHAR(128) NOT NULL,
    plugin_slug VARCHAR(128) NOT NULL,
    plugin_version VARCHAR(64) NOT NULL,
    hook_event VARCHAR(128) NOT NULL,
    permissions_json TEXT NOT NULL,
    signature_sha256 VARCHAR(64) NOT NULL,
    sandbox_memory_mb INTEGER NOT NULL,
    sandbox_timeout_ms INTEGER NOT NULL,
    enabled BOOLEAN NOT NULL DEFAULT TRUE,
    status VARCHAR(32) NOT NULL,
    payload_sha256 VARCHAR(64) NOT NULL,
    version INTEGER NOT NULL DEFAULT 1,
    created_by VARCHAR(128) NOT NULL,
    created_at TIMESTAMP NOT NULL,
    updated_at TIMESTAMP NOT NULL,
    CONSTRAINT uq_r32_plugin_manifests_tenant_idem UNIQUE (tenant_id, idempotency_key)
);

CREATE INDEX IF NOT EXISTS idx_r32_plugin_manifests_tenant_created
    ON rj_stirling_pdf_plugin_manifests_f32 (tenant_id, created_at DESC);

CREATE INDEX IF NOT EXISTS idx_r32_plugin_manifests_tenant_slug
    ON rj_stirling_pdf_plugin_manifests_f32 (tenant_id, plugin_slug);

CREATE INDEX IF NOT EXISTS idx_r32_plugin_manifests_tenant_hook
    ON rj_stirling_pdf_plugin_manifests_f32 (tenant_id, hook_event);

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_plugin_usage_f32 (
    id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(128) NOT NULL,
    manifest_id VARCHAR(64),
    operation VARCHAR(64) NOT NULL,
    actor_id VARCHAR(128) NOT NULL,
    units INTEGER NOT NULL DEFAULT 1,
    status_code INTEGER NOT NULL,
    event_type VARCHAR(160) NOT NULL,
    correlation_id VARCHAR(128) NOT NULL,
    recorded_at TIMESTAMP NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_r32_plugin_usage_tenant_recorded
    ON rj_stirling_pdf_plugin_usage_f32 (tenant_id, recorded_at DESC);

CREATE INDEX IF NOT EXISTS idx_r32_plugin_usage_tenant_manifest
    ON rj_stirling_pdf_plugin_usage_f32 (tenant_id, manifest_id);
