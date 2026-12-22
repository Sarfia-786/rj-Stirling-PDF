-- R43-F48: Visual PDF Pipeline DAG Builder
-- PostgreSQL & H2 compatible migration

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_pipeline_dags_f48 (
    id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(128) NOT NULL,
    idempotency_key VARCHAR(128) NOT NULL,
    pipeline_name VARCHAR(200) NOT NULL,
    execution_mode VARCHAR(32) NOT NULL,
    max_concurrency INTEGER NOT NULL,
    step_nodes_json TEXT NOT NULL,
    step_edges_json TEXT NOT NULL,
    topological_order_json TEXT NOT NULL,
    manifest_hmac VARCHAR(64) NOT NULL,
    status VARCHAR(32) NOT NULL,
    payload_sha256 VARCHAR(64) NOT NULL,
    version BIGINT NOT NULL DEFAULT 1,
    created_by VARCHAR(128) NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL,
    CONSTRAINT uq_rj_stirling_pdf_dag_f48_tenant_idem UNIQUE (tenant_id, idempotency_key),
    CONSTRAINT chk_rj_stirling_pdf_dag_f48_mode CHECK (
        execution_mode = 'SYNC'
        OR execution_mode = 'ASYNC_WORKER'
        OR execution_mode = 'STREAMING'
    ),
    CONSTRAINT chk_rj_stirling_pdf_dag_f48_conc CHECK (
        max_concurrency >= 1 AND max_concurrency <= 64
    ),
    CONSTRAINT chk_rj_stirling_pdf_dag_f48_status CHECK (
        status = 'DRAFT' OR status = 'ACTIVE' OR status = 'PAUSED' OR status = 'ARCHIVED'
    )
);

CREATE INDEX IF NOT EXISTS idx_rj_stirling_pdf_dag_f48_tenant_status
    ON rj_stirling_pdf_pipeline_dags_f48 (tenant_id, status, updated_at DESC);

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_pipeline_dag_usage_f48 (
    id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(128) NOT NULL,
    dag_id VARCHAR(64),
    operation VARCHAR(64) NOT NULL,
    actor_id VARCHAR(128) NOT NULL,
    idempotency_key VARCHAR(128),
    step_count INTEGER NOT NULL DEFAULT 1,
    http_status INTEGER NOT NULL,
    event_type VARCHAR(160) NOT NULL,
    correlation_id VARCHAR(128) NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
    CONSTRAINT fk_rj_stirling_pdf_dag_usage_f48_dag
        FOREIGN KEY (dag_id)
        REFERENCES rj_stirling_pdf_pipeline_dags_f48 (id)
        ON DELETE CASCADE
);

CREATE INDEX IF NOT EXISTS idx_rj_stirling_pdf_dag_usage_f48_tenant_created
    ON rj_stirling_pdf_pipeline_dag_usage_f48 (tenant_id, created_at DESC);
