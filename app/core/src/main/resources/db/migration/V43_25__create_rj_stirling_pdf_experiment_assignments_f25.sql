-- R43-F25: R16 Feature Flags & Controlled Rollout SDK (Part of #5)
-- Real SQL schema for tenant-scoped feature flags, deterministic SHA-256 sticky evaluations,
-- and an immutable usage ledger.

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_experiment_assignments_f25 (
    id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(128) NOT NULL,
    idempotency_key VARCHAR(128) NOT NULL,
    flag_key VARCHAR(128) NOT NULL,
    description TEXT NOT NULL,
    enabled BOOLEAN NOT NULL DEFAULT TRUE,
    rollout_percentage DOUBLE PRECISION NOT NULL DEFAULT 0.0,
    targeting_rule_json TEXT NOT NULL,
    variants_json TEXT NOT NULL,
    salt VARCHAR(128) NOT NULL,
    payload_sha256 VARCHAR(64) NOT NULL,
    version BIGINT NOT NULL DEFAULT 1,
    created_by VARCHAR(128) NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL,
    CONSTRAINT uq_f25_tenant_idempotency UNIQUE (tenant_id, idempotency_key),
    CONSTRAINT uq_f25_tenant_flag_key UNIQUE (tenant_id, flag_key),
    CONSTRAINT chk_f25_rollout_percentage CHECK (rollout_percentage >= 0.0 AND rollout_percentage <= 100.0)
);

CREATE INDEX IF NOT EXISTS idx_f25_flags_tenant_created
    ON rj_stirling_pdf_experiment_assignments_f25 (tenant_id, created_at DESC);

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_flag_evaluations_f25 (
    id VARCHAR(64) PRIMARY KEY,
    flag_id VARCHAR(64) NOT NULL,
    tenant_id VARCHAR(128) NOT NULL,
    flag_key VARCHAR(128) NOT NULL,
    subject_id VARCHAR(256) NOT NULL,
    bucket DOUBLE PRECISION NOT NULL,
    matched BOOLEAN NOT NULL,
    variant VARCHAR(128) NOT NULL,
    reason VARCHAR(64) NOT NULL,
    attributes_json TEXT NOT NULL,
    evaluated_by VARCHAR(128) NOT NULL,
    evaluated_at TIMESTAMP WITH TIME ZONE NOT NULL,
    CONSTRAINT fk_f25_evaluations_flag
        FOREIGN KEY (flag_id)
        REFERENCES rj_stirling_pdf_experiment_assignments_f25 (id)
        ON DELETE CASCADE
);

CREATE INDEX IF NOT EXISTS idx_f25_evaluations_flag_time
    ON rj_stirling_pdf_flag_evaluations_f25 (flag_id, evaluated_at DESC);

CREATE INDEX IF NOT EXISTS idx_f25_evaluations_tenant_subject
    ON rj_stirling_pdf_flag_evaluations_f25 (tenant_id, subject_id);

-- Immutable usage ledger: intentionally does not cascade delete when a flag is removed.
CREATE TABLE IF NOT EXISTS rj_stirling_pdf_flag_usage_f25 (
    id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(128) NOT NULL,
    flag_id VARCHAR(64),
    flag_key VARCHAR(128),
    action VARCHAR(64) NOT NULL,
    actor_id VARCHAR(128) NOT NULL,
    units BIGINT NOT NULL DEFAULT 1,
    metadata_json TEXT NOT NULL,
    recorded_at TIMESTAMP WITH TIME ZONE NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_f25_usage_tenant_recorded
    ON rj_stirling_pdf_flag_usage_f25 (tenant_id, recorded_at DESC);
