-- R43-F80: Autonomous Natural-Language AI Execution
-- PostgreSQL & H2 compatible migration

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_auto_nl_plans_f80 (
    id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(128) NOT NULL,
    idempotency_key VARCHAR(128) NOT NULL,
    plan_name VARCHAR(200) NOT NULL,
    nl_prompt VARCHAR(1024) NOT NULL,
    execution_mode VARCHAR(32) NOT NULL,
    dag_nodes_json VARCHAR(2048) NOT NULL,
    dag_edges_json VARCHAR(2048) NOT NULL,
    require_human_approval BOOLEAN NOT NULL DEFAULT TRUE,
    plan_hmac VARCHAR(64) NOT NULL,
    status VARCHAR(32) NOT NULL,
    payload_sha256 VARCHAR(64) NOT NULL,
    version BIGINT NOT NULL DEFAULT 1,
    created_by VARCHAR(128) NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL,
    CONSTRAINT uq_rj_stirling_pdf_nlx_f80_tenant_idem UNIQUE (tenant_id, idempotency_key),
    CONSTRAINT chk_rj_stirling_pdf_nlx_f80_mode CHECK (
        execution_mode = 'DRY_RUN' OR execution_mode = 'SUPERVISED' OR execution_mode = 'AUTONOMOUS'
    ),
    CONSTRAINT chk_rj_stirling_pdf_nlx_f80_status CHECK (
        status = 'DRAFT' OR status = 'VALIDATED' OR status = 'EXECUTED' OR status = 'FAILED'
    )
);

CREATE INDEX IF NOT EXISTS idx_rj_stirling_pdf_nlx_f80_tenant_status
    ON rj_stirling_pdf_auto_nl_plans_f80 (tenant_id, status, updated_at DESC);

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_auto_nl_usage_f80 (
    id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(128) NOT NULL,
    plan_id VARCHAR(64),
    operation VARCHAR(64) NOT NULL,
    actor_id VARCHAR(128) NOT NULL,
    idempotency_key VARCHAR(128),
    node_count INTEGER NOT NULL DEFAULT 1,
    http_status INTEGER NOT NULL,
    event_type VARCHAR(160) NOT NULL,
    correlation_id VARCHAR(128) NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
    CONSTRAINT fk_rj_stirling_pdf_nlx_usage_f80_plan
        FOREIGN KEY (plan_id)
        REFERENCES rj_stirling_pdf_auto_nl_plans_f80 (id)
        ON DELETE CASCADE
);

CREATE INDEX IF NOT EXISTS idx_rj_stirling_pdf_nlx_usage_f80_tenant_created
    ON rj_stirling_pdf_auto_nl_usage_f80 (tenant_id, created_at DESC);
