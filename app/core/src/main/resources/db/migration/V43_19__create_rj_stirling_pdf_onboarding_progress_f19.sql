-- R43-F19: Zero-Friction Importer & Interactive Templates
-- Creates tenant-scoped onboarding progress, cascading CloudEvents log, and immutable usage ledger.

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_onboarding_progress_f19 (
    id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(128) NOT NULL,
    idempotency_key VARCHAR(255) NOT NULL,
    template_key VARCHAR(128) NOT NULL,
    source_format VARCHAR(64) NOT NULL,
    current_stage VARCHAR(32) NOT NULL,
    step_order_json TEXT NOT NULL,
    template_sha256 VARCHAR(64) NOT NULL,
    imported_item_count INTEGER NOT NULL DEFAULT 0,
    payload_sha256 VARCHAR(64) NOT NULL,
    version BIGINT NOT NULL DEFAULT 1,
    created_by VARCHAR(128) NOT NULL,
    created_at TIMESTAMP NOT NULL,
    updated_at TIMESTAMP NOT NULL,
    CONSTRAINT uq_r19_onboarding_tenant_idempotency UNIQUE (tenant_id, idempotency_key)
);

CREATE INDEX IF NOT EXISTS idx_r19_onboarding_tenant_created
    ON rj_stirling_pdf_onboarding_progress_f19 (tenant_id, created_at);

CREATE INDEX IF NOT EXISTS idx_r19_onboarding_tenant_stage
    ON rj_stirling_pdf_onboarding_progress_f19 (tenant_id, current_stage);

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_onboarding_events_f19 (
    event_id VARCHAR(64) PRIMARY KEY,
    onboarding_id VARCHAR(64) NOT NULL,
    tenant_id VARCHAR(128) NOT NULL,
    event_type VARCHAR(128) NOT NULL,
    from_stage VARCHAR(32),
    to_stage VARCHAR(32) NOT NULL,
    cloudevent_json TEXT NOT NULL,
    actor_id VARCHAR(128) NOT NULL,
    occurred_at TIMESTAMP NOT NULL,
    CONSTRAINT fk_r19_onboarding_events_progress
        FOREIGN KEY (onboarding_id)
        REFERENCES rj_stirling_pdf_onboarding_progress_f19 (id)
        ON DELETE CASCADE
);

CREATE INDEX IF NOT EXISTS idx_r19_onboarding_events_session
    ON rj_stirling_pdf_onboarding_events_f19 (onboarding_id, occurred_at);

CREATE INDEX IF NOT EXISTS idx_r19_onboarding_events_tenant
    ON rj_stirling_pdf_onboarding_events_f19 (tenant_id, occurred_at);

-- Immutable append-only usage ledger; intentionally not cascading on onboarding deletion.
CREATE TABLE IF NOT EXISTS rj_stirling_pdf_onboarding_usage_f19 (
    ledger_id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(128) NOT NULL,
    onboarding_id VARCHAR(64),
    operation VARCHAR(64) NOT NULL,
    actor_id VARCHAR(128) NOT NULL,
    imported_item_count INTEGER NOT NULL DEFAULT 0,
    latency_ms BIGINT NOT NULL DEFAULT 0,
    http_status INTEGER NOT NULL,
    correlation_id VARCHAR(128) NOT NULL,
    recorded_at TIMESTAMP NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_r19_onboarding_usage_tenant_recorded
    ON rj_stirling_pdf_onboarding_usage_f19 (tenant_id, recorded_at);
