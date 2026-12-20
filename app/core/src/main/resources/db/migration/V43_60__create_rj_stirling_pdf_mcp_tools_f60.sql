-- R43-F60: MCP Server for Agentic PDF Ops (Part of #6)
-- Uses ANSI OR predicates in CHECK constraints for H2 2.4.240 and PostgreSQL compatibility.

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_mcp_tools_f60 (
    id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(128) NOT NULL,
    idempotency_key VARCHAR(128) NOT NULL,
    tool_name VARCHAR(255) NOT NULL,
    transport_mode VARCHAR(64) NOT NULL,
    max_pages_per_call INTEGER NOT NULL,
    require_human_approval BOOLEAN NOT NULL DEFAULT FALSE,
    manifest_hmac VARCHAR(128) NOT NULL,
    status VARCHAR(32) NOT NULL,
    payload_sha256 VARCHAR(64) NOT NULL,
    version INTEGER NOT NULL DEFAULT 1,
    created_by VARCHAR(128) NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT uq_r60_mcp_tools_tenant_idem UNIQUE (tenant_id, idempotency_key),
    CONSTRAINT ck_r60_transport_mode CHECK (
        transport_mode = 'STDIO'
        OR transport_mode = 'SSE_HTTP'
        OR transport_mode = 'STREAMABLE_HTTP'
    ),
    CONSTRAINT ck_r60_max_pages_per_call CHECK (
        max_pages_per_call >= 1 AND max_pages_per_call <= 5000
    ),
    CONSTRAINT ck_r60_status CHECK (
        status = 'ENABLED'
        OR status = 'SANDBOX_ONLY'
        OR status = 'DISABLED'
    ),
    CONSTRAINT ck_r60_version CHECK (version >= 1)
);

CREATE INDEX IF NOT EXISTS idx_r60_mcp_tools_tenant_created
    ON rj_stirling_pdf_mcp_tools_f60 (tenant_id, created_at);

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_mcp_tool_usage_f60 (
    id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(128) NOT NULL,
    mcp_tool_id VARCHAR(64) NOT NULL,
    operation VARCHAR(64) NOT NULL,
    actor_id VARCHAR(128) NOT NULL,
    idempotency_key VARCHAR(128),
    max_pages_per_call INTEGER NOT NULL DEFAULT 0,
    http_status INTEGER NOT NULL,
    event_type VARCHAR(128) NOT NULL,
    correlation_id VARCHAR(128) NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT fk_r60_usage_mcp_tool FOREIGN KEY (mcp_tool_id)
        REFERENCES rj_stirling_pdf_mcp_tools_f60 (id)
        ON DELETE CASCADE,
    CONSTRAINT ck_r60_usage_max_pages CHECK (
        max_pages_per_call >= 0 AND max_pages_per_call <= 5000
    ),
    CONSTRAINT ck_r60_usage_http_status CHECK (
        http_status >= 100 AND http_status <= 599
    )
);

CREATE INDEX IF NOT EXISTS idx_r60_usage_tenant_created
    ON rj_stirling_pdf_mcp_tool_usage_f60 (tenant_id, created_at);

CREATE INDEX IF NOT EXISTS idx_r60_usage_tenant_tool
    ON rj_stirling_pdf_mcp_tool_usage_f60 (tenant_id, mcp_tool_id);
