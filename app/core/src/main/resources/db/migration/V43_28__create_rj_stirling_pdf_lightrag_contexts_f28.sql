CREATE TABLE IF NOT EXISTS rj_stirling_pdf_lightrag_contexts_f28 (
    id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(128) NOT NULL,
    idempotency_key VARCHAR(128) NOT NULL,
    graph_name VARCHAR(128) NOT NULL,
    entity_seed VARCHAR(255) NOT NULL,
    max_hops INT NOT NULL DEFAULT 2,
    context_query TEXT NOT NULL,
    edges_json TEXT NOT NULL,
    subgraph_sha256 VARCHAR(64) NOT NULL,
    reachable_nodes_json TEXT NOT NULL,
    status VARCHAR(32) NOT NULL DEFAULT 'ACTIVE',
    degraded_mode BOOLEAN NOT NULL DEFAULT FALSE,
    payload_sha256 VARCHAR(64) NOT NULL,
    version BIGINT NOT NULL DEFAULT 1,
    created_by VARCHAR(128) NOT NULL,
    created_at TIMESTAMP NOT NULL,
    updated_at TIMESTAMP NOT NULL,
    UNIQUE (tenant_id, idempotency_key)
);

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_lightrag_hops_f28 (
    hop_id VARCHAR(64) PRIMARY KEY,
    context_id VARCHAR(64) NOT NULL,
    tenant_id VARCHAR(128) NOT NULL,
    source_node VARCHAR(255) NOT NULL,
    target_node VARCHAR(255) NOT NULL,
    hop_depth INT NOT NULL,
    recorded_at TIMESTAMP NOT NULL,
    CONSTRAINT fk_lightrag_hops_ctx_f28
        FOREIGN KEY (context_id) REFERENCES rj_stirling_pdf_lightrag_contexts_f28(id)
        ON DELETE CASCADE
);

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_lightrag_usage_f28 (
    ledger_id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(128) NOT NULL,
    context_id VARCHAR(64) NOT NULL,
    action VARCHAR(64) NOT NULL,
    units INT NOT NULL DEFAULT 1,
    actor VARCHAR(128) NOT NULL,
    recorded_at TIMESTAMP NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_lightrag_tenant_graph_f28
    ON rj_stirling_pdf_lightrag_contexts_f28 (tenant_id, graph_name);
CREATE INDEX IF NOT EXISTS idx_lightrag_usage_tenant_f28
    ON rj_stirling_pdf_lightrag_usage_f28 (tenant_id, recorded_at);
