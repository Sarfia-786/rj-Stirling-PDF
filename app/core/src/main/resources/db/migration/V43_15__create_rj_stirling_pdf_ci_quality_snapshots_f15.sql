-- Feature R43-F15: Automated Contract, Load & Regression CI Suite
-- Creates tenant-scoped CI quality snapshots, cascading DAG stage edges, and immutable usage ledger.

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_ci_quality_snapshots_f15 (
    id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(128) NOT NULL,
    idempotency_key VARCHAR(256) NOT NULL,
    request_hash VARCHAR(64) NOT NULL,
    suite_name VARCHAR(256) NOT NULL,
    commit_sha VARCHAR(128) NOT NULL,
    p95_latency_ms BIGINT NOT NULL,
    p99_latency_ms BIGINT NOT NULL,
    p95_budget_ms BIGINT NOT NULL,
    p99_budget_ms BIGINT NOT NULL,
    passed_tests INTEGER NOT NULL,
    failed_tests INTEGER NOT NULL,
    skipped_tests INTEGER NOT NULL,
    fixture_sha256 VARCHAR(64) NOT NULL,
    stage_order_json TEXT NOT NULL,
    gate_status VARCHAR(64) NOT NULL,
    version BIGINT NOT NULL DEFAULT 1,
    created_by VARCHAR(128) NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT uq_r15_ci_snapshots_tenant_idem UNIQUE (tenant_id, idempotency_key)
);

CREATE INDEX IF NOT EXISTS idx_r15_ci_snapshots_tenant_created
    ON rj_stirling_pdf_ci_quality_snapshots_f15 (tenant_id, created_at DESC);

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_ci_stage_edges_f15 (
    id VARCHAR(64) PRIMARY KEY,
    snapshot_id VARCHAR(64) NOT NULL,
    tenant_id VARCHAR(128) NOT NULL,
    stage_name VARCHAR(128) NOT NULL,
    depends_on_stage VARCHAR(128),
    execution_rank INTEGER NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT fk_r15_ci_stage_edges_snapshot
        FOREIGN KEY (snapshot_id)
        REFERENCES rj_stirling_pdf_ci_quality_snapshots_f15 (id)
        ON DELETE CASCADE
);

CREATE INDEX IF NOT EXISTS idx_r15_ci_stage_edges_snapshot
    ON rj_stirling_pdf_ci_stage_edges_f15 (snapshot_id);

CREATE INDEX IF NOT EXISTS idx_r15_ci_stage_edges_tenant
    ON rj_stirling_pdf_ci_stage_edges_f15 (tenant_id, snapshot_id);

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_ci_usage_f15 (
    id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(128) NOT NULL,
    principal_id VARCHAR(128) NOT NULL,
    operation VARCHAR(64) NOT NULL,
    snapshot_id VARCHAR(64),
    gate_status VARCHAR(64),
    latency_ms BIGINT NOT NULL,
    http_status INTEGER NOT NULL,
    correlation_id VARCHAR(128) NOT NULL,
    recorded_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE INDEX IF NOT EXISTS idx_r15_ci_usage_tenant_recorded
    ON rj_stirling_pdf_ci_usage_f15 (tenant_id, recorded_at DESC);
