-- R43-F56: R22 ReBAC Workspace & Audit Trail
-- PostgreSQL & H2 compatible migration

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_rebac_tuples_f56 (
    id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(128) NOT NULL,
    idempotency_key VARCHAR(128) NOT NULL,
    namespace VARCHAR(32) NOT NULL,
    object_id VARCHAR(128) NOT NULL,
    relation VARCHAR(32) NOT NULL,
    subject_ref VARCHAR(160) NOT NULL,
    audit_chain_hmac VARCHAR(64) NOT NULL,
    status VARCHAR(32) NOT NULL,
    payload_sha256 VARCHAR(64) NOT NULL,
    version BIGINT NOT NULL DEFAULT 1,
    created_by VARCHAR(128) NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL,
    CONSTRAINT uq_rj_stirling_pdf_rebac_f56_tenant_idem UNIQUE (tenant_id, idempotency_key),
    CONSTRAINT chk_rj_stirling_pdf_rebac_f56_ns CHECK (
        namespace = 'WORKSPACE'
        OR namespace = 'FOLDER'
        OR namespace = 'DOCUMENT'
        OR namespace = 'PIPELINE'
    ),
    CONSTRAINT chk_rj_stirling_pdf_rebac_f56_rel CHECK (
        relation = 'OWNER'
        OR relation = 'EDITOR'
        OR relation = 'REVIEWER'
        OR relation = 'VIEWER'
    ),
    CONSTRAINT chk_rj_stirling_pdf_rebac_f56_status CHECK (
        status = 'ACTIVE' OR status = 'SUSPENDED' OR status = 'REVOKED'
    )
);

CREATE INDEX IF NOT EXISTS idx_rj_stirling_pdf_rebac_f56_tenant_status
    ON rj_stirling_pdf_rebac_tuples_f56 (tenant_id, status, updated_at DESC);

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_rebac_usage_f56 (
    id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(128) NOT NULL,
    tuple_id VARCHAR(64),
    operation VARCHAR(64) NOT NULL,
    actor_id VARCHAR(128) NOT NULL,
    idempotency_key VARCHAR(128),
    relation VARCHAR(32) NOT NULL,
    http_status INTEGER NOT NULL,
    event_type VARCHAR(160) NOT NULL,
    correlation_id VARCHAR(128) NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
    CONSTRAINT fk_rj_stirling_pdf_rebac_usage_f56_tuple
        FOREIGN KEY (tuple_id)
        REFERENCES rj_stirling_pdf_rebac_tuples_f56 (id)
        ON DELETE CASCADE
);

CREATE INDEX IF NOT EXISTS idx_rj_stirling_pdf_rebac_usage_f56_tenant_created
    ON rj_stirling_pdf_rebac_usage_f56 (tenant_id, created_at DESC);
