CREATE TABLE IF NOT EXISTS rj_stirling_pdf_ai_routing_traces_f10 (
    id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(128) NOT NULL,
    idempotency_key VARCHAR(128) NOT NULL,
    payload_sha256 VARCHAR(64) NOT NULL,
    state VARCHAR(32) NOT NULL,
    version BIGINT NOT NULL,
    selected_model VARCHAR(128) NOT NULL,
    provider VARCHAR(64) NOT NULL,
    estimated_cost_usd DOUBLE PRECISION NOT NULL,
    estimated_latency_ms INT NOT NULL,
    quality_score DOUBLE PRECISION NOT NULL,
    dlp_blocked BOOLEAN NOT NULL,
    dlp_findings_count INT NOT NULL,
    dlp_mode VARCHAR(16) NOT NULL,
    sanitized_prompt TEXT,
    dlp_findings_json TEXT,
    routing_receipt_hmac VARCHAR(64) NOT NULL,
    audit_checksum VARCHAR(64) NOT NULL,
    degraded_fallback_used BOOLEAN NOT NULL,
    latency_ms BIGINT NOT NULL,
    created_by VARCHAR(128) NOT NULL,
    created_at TIMESTAMP NOT NULL,
    updated_at TIMESTAMP NOT NULL,
    CONSTRAINT uq_r38_ai_routing_traces_f10_tenant_idem UNIQUE (tenant_id, idempotency_key)
);

CREATE INDEX IF NOT EXISTS idx_r38_ai_routing_traces_f10_tenant_created
    ON rj_stirling_pdf_ai_routing_traces_f10 (tenant_id, created_at);

CREATE INDEX IF NOT EXISTS idx_r38_ai_routing_traces_f10_tenant_state
    ON rj_stirling_pdf_ai_routing_traces_f10 (tenant_id, state);

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_ai_routing_audit_f10 (
    id VARCHAR(64) PRIMARY KEY,
    trace_id VARCHAR(64) NOT NULL,
    tenant_id VARCHAR(128) NOT NULL,
    sequence_no INT NOT NULL,
    previous_state VARCHAR(32),
    new_state VARCHAR(32) NOT NULL,
    actor_id VARCHAR(128) NOT NULL,
    reason VARCHAR(512),
    previous_hash VARCHAR(64) NOT NULL,
    entry_hash VARCHAR(64) NOT NULL,
    occurred_at TIMESTAMP NOT NULL,
    CONSTRAINT fk_r38_ai_routing_audit_f10_trace
        FOREIGN KEY (trace_id)
        REFERENCES rj_stirling_pdf_ai_routing_traces_f10 (id)
        ON DELETE CASCADE,
    CONSTRAINT uq_r38_ai_routing_audit_f10_trace_seq UNIQUE (trace_id, sequence_no)
);

CREATE INDEX IF NOT EXISTS idx_r38_ai_routing_audit_f10_trace_seq
    ON rj_stirling_pdf_ai_routing_audit_f10 (trace_id, sequence_no);
