-- R43-F40: Final Platform Integration
-- PostgreSQL & H2 compatible migration

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_platform_integrations_f40 (
    id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(128) NOT NULL,
    idempotency_key VARCHAR(128) NOT NULL,
    manifest_name VARCHAR(160) NOT NULL,
    rollout_stage VARCHAR(32) NOT NULL,
    health_quorum_pct INTEGER NOT NULL,
    module_nodes_json TEXT NOT NULL,
    module_edges_json TEXT NOT NULL,
    attestation_hmac VARCHAR(64) NOT NULL,
    status VARCHAR(32) NOT NULL,
    payload_sha256 VARCHAR(64) NOT NULL,
    version BIGINT NOT NULL DEFAULT 1,
    created_by VARCHAR(128) NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL,
    CONSTRAINT uq_rj_stirling_pdf_int_f40_tenant_idem UNIQUE (tenant_id, idempotency_key),
    CONSTRAINT chk_rj_stirling_pdf_int_f40_stage CHECK (
        rollout_stage = 'CANARY' OR rollout_stage = 'STAGED' OR rollout_stage = 'GLOBAL'
    ),
    CONSTRAINT chk_rj_stirling_pdf_int_f40_quorum CHECK (
        health_quorum_pct >= 50 AND health_quorum_pct <= 100
    ),
    CONSTRAINT chk_rj_stirling_pdf_int_f40_status CHECK (
        status = 'ACTIVE' OR status = 'VERIFYING' OR status = 'PAUSED'
    )
);

CREATE INDEX IF NOT EXISTS idx_rj_stirling_pdf_int_f40_tenant_status
    ON rj_stirling_pdf_platform_integrations_f40 (tenant_id, status, updated_at DESC);

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_platform_integration_usage_f40 (
    id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(128) NOT NULL,
    integration_id VARCHAR(64),
    operation VARCHAR(64) NOT NULL,
    actor_id VARCHAR(128) NOT NULL,
    idempotency_key VARCHAR(128),
    health_quorum_pct INTEGER NOT NULL DEFAULT 0,
    http_status INTEGER NOT NULL,
    event_type VARCHAR(160) NOT NULL,
    correlation_id VARCHAR(128) NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
    CONSTRAINT fk_rj_stirling_pdf_int_usage_f40_int
        FOREIGN KEY (integration_id)
        REFERENCES rj_stirling_pdf_platform_integrations_f40 (id)
        ON DELETE CASCADE
);

CREATE INDEX IF NOT EXISTS idx_rj_stirling_pdf_int_usage_f40_tenant_created
    ON rj_stirling_pdf_platform_integration_usage_f40 (tenant_id, created_at DESC);
