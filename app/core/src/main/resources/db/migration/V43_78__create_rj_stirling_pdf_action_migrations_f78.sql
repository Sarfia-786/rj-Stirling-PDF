-- R43-F78: One-Click Adobe/Foxit Action Migrator (Part of #6)
-- ANSI CHECK syntax used for H2 2.4.240 and PostgreSQL compatibility.

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_action_migrations_f78 (
    id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(128) NOT NULL,
    idempotency_key VARCHAR(128) NOT NULL,
    migration_name VARCHAR(255) NOT NULL,
    source_vendor VARCHAR(32) NOT NULL CHECK (
        source_vendor = 'ADOBE_ACROBAT'
        OR source_vendor = 'FOXIT_EDITOR'
        OR source_vendor = 'NITRO_PDF'
        OR source_vendor = 'BLUEBEAM'
    ),
    step_count INTEGER NOT NULL CHECK (step_count >= 1 AND step_count <= 200),
    dry_run_mode BOOLEAN NOT NULL DEFAULT TRUE,
    preserve_metadata BOOLEAN NOT NULL DEFAULT TRUE,
    migration_hmac VARCHAR(128) NOT NULL,
    status VARCHAR(32) NOT NULL CHECK (
        status = 'DRAFT'
        OR status = 'VALIDATED'
        OR status = 'MIGRATED'
        OR status = 'FAILED'
    ),
    payload_sha256 VARCHAR(64) NOT NULL,
    version INTEGER NOT NULL DEFAULT 1 CHECK (version >= 1),
    created_by VARCHAR(128) NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT uq_r78_mig_tenant_idem UNIQUE (tenant_id, idempotency_key)
);

CREATE INDEX IF NOT EXISTS idx_r78_mig_tenant_status
    ON rj_stirling_pdf_action_migrations_f78 (tenant_id, status);

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_action_migration_usage_f78 (
    id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(128) NOT NULL,
    migration_id VARCHAR(64) NOT NULL,
    operation VARCHAR(64) NOT NULL,
    actor_id VARCHAR(128) NOT NULL,
    idempotency_key VARCHAR(128),
    step_count INTEGER NOT NULL DEFAULT 0,
    http_status INTEGER NOT NULL,
    event_type VARCHAR(64) NOT NULL,
    correlation_id VARCHAR(128) NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT fk_r78_usage_migration
        FOREIGN KEY (migration_id)
        REFERENCES rj_stirling_pdf_action_migrations_f78 (id)
        ON DELETE CASCADE
);

CREATE INDEX IF NOT EXISTS idx_r78_usage_migration_id
    ON rj_stirling_pdf_action_migration_usage_f78 (migration_id);

CREATE INDEX IF NOT EXISTS idx_r78_usage_tenant_created
    ON rj_stirling_pdf_action_migration_usage_f78 (tenant_id, created_at);
