-- V43_12: Typed MCP Server & Tool-Schema Contract (R43-F12)
CREATE TABLE IF NOT EXISTS rj_stirling_pdf_mcp_tool_invocations_f12 (
    id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(128) NOT NULL,
    idempotency_key VARCHAR(128) NOT NULL,
    tool_name VARCHAR(128) NOT NULL,
    schema_version VARCHAR(32) NOT NULL,
    parameters_json TEXT NOT NULL,
    payload_sha256 VARCHAR(64) NOT NULL,
    capability_token_hmac VARCHAR(64) NOT NULL,
    requires_approval BOOLEAN NOT NULL,
    approval_status VARCHAR(32) NOT NULL,
    approved_by VARCHAR(128) NULL,
    decision_reason TEXT NULL,
    depends_on_json TEXT NOT NULL,
    execution_order_json TEXT NOT NULL,
    version BIGINT NOT NULL DEFAULT 1,
    created_by VARCHAR(128) NOT NULL,
    created_at TIMESTAMP NOT NULL,
    updated_at TIMESTAMP NOT NULL,
    CONSTRAINT uq_f12_tenant_idem UNIQUE (tenant_id, idempotency_key)
);

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_mcp_approval_audit_f12 (
    audit_id VARCHAR(64) PRIMARY KEY,
    invocation_id VARCHAR(64) NOT NULL,
    tenant_id VARCHAR(128) NOT NULL,
    actor_id VARCHAR(128) NOT NULL,
    from_status VARCHAR(32) NOT NULL,
    to_status VARCHAR(32) NOT NULL,
    reason TEXT NULL,
    recorded_at TIMESTAMP NOT NULL,
    CONSTRAINT fk_f12_audit_invocation FOREIGN KEY (invocation_id)
        REFERENCES rj_stirling_pdf_mcp_tool_invocations_f12 (id) ON DELETE CASCADE
);

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_mcp_usage_f12 (
    usage_id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(128) NOT NULL,
    principal_id VARCHAR(128) NOT NULL,
    operation VARCHAR(64) NOT NULL,
    resource_id VARCHAR(64) NOT NULL,
    server_latency_ms BIGINT NOT NULL,
    status_code INTEGER NOT NULL,
    recorded_at TIMESTAMP NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_f12_tenant_status
    ON rj_stirling_pdf_mcp_tool_invocations_f12 (tenant_id, approval_status);
CREATE INDEX IF NOT EXISTS idx_f12_usage_tenant
    ON rj_stirling_pdf_mcp_usage_f12 (tenant_id, recorded_at);
