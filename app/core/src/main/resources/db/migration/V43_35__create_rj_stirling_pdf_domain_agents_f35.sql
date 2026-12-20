CREATE TABLE IF NOT EXISTS rj_stirling_pdf_domain_agents_f35 (
    id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(128) NOT NULL,
    idempotency_key VARCHAR(128) NOT NULL,
    agent_name VARCHAR(128) NOT NULL,
    goal_prompt TEXT NOT NULL,
    max_iterations INT NOT NULL DEFAULT 5,
    target_latency_ms DOUBLE PRECISION NOT NULL,
    baseline_latency_ms DOUBLE PRECISION NOT NULL,
    observed_latency_ms DOUBLE PRECISION NOT NULL,
    improvement_pct DOUBLE PRECISION NOT NULL,
    degraded_mode BOOLEAN NOT NULL DEFAULT FALSE,
    status VARCHAR(32) NOT NULL DEFAULT 'ACTIVE',
    plan_sha256 VARCHAR(64) NOT NULL,
    payload_sha256 VARCHAR(64) NOT NULL,
    version BIGINT NOT NULL DEFAULT 1,
    created_by VARCHAR(128) NOT NULL,
    created_at TIMESTAMP NOT NULL,
    updated_at TIMESTAMP NOT NULL,
    UNIQUE (tenant_id, idempotency_key)
);

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_domain_agent_usage_f35 (
    ledger_id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(128) NOT NULL,
    agent_id VARCHAR(64) NOT NULL,
    action VARCHAR(64) NOT NULL,
    units INT NOT NULL DEFAULT 1,
    actor VARCHAR(128) NOT NULL,
    recorded_at TIMESTAMP NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_domain_agents_tenant_f35
    ON rj_stirling_pdf_domain_agents_f35 (tenant_id, agent_name);
