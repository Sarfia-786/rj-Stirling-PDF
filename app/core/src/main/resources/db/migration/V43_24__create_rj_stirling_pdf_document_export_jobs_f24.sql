-- R43-F24: R01 Deterministic PDF & Branded Report Export
-- Tables: export jobs, cascading lifecycle events, and immutable usage ledger.

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_document_export_jobs_f24 (
    id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(128) NOT NULL,
    idempotency_key VARCHAR(255) NOT NULL,
    template_name VARCHAR(128) NOT NULL,
    export_format VARCHAR(32) NOT NULL,
    brand_profile VARCHAR(128) NOT NULL,
    ast_json TEXT NOT NULL,
    rendered_html_sha256 CHAR(64) NOT NULL,
    pdfa_profile VARCHAR(32) NOT NULL,
    job_status VARCHAR(32) NOT NULL,
    page_count INTEGER NOT NULL DEFAULT 1,
    render_latency_ms BIGINT NOT NULL DEFAULT 0,
    degraded_mode BOOLEAN NOT NULL DEFAULT FALSE,
    payload_sha256 CHAR(64) NOT NULL,
    version BIGINT NOT NULL DEFAULT 1,
    created_by VARCHAR(128) NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT uq_r24_export_jobs_tenant_idem UNIQUE (tenant_id, idempotency_key)
);

CREATE INDEX IF NOT EXISTS idx_r24_export_jobs_tenant_created
    ON rj_stirling_pdf_document_export_jobs_f24 (tenant_id, created_at DESC);

CREATE INDEX IF NOT EXISTS idx_r24_export_jobs_tenant_status
    ON rj_stirling_pdf_document_export_jobs_f24 (tenant_id, job_status);

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_document_export_events_f24 (
    id VARCHAR(64) PRIMARY KEY,
    job_id VARCHAR(64) NOT NULL,
    tenant_id VARCHAR(128) NOT NULL,
    event_type VARCHAR(160) NOT NULL,
    event_source VARCHAR(160) NOT NULL,
    spec_version VARCHAR(16) NOT NULL DEFAULT '1.0',
    from_status VARCHAR(32),
    to_status VARCHAR(32) NOT NULL,
    actor_id VARCHAR(128) NOT NULL,
    correlation_id VARCHAR(128),
    payload_json TEXT NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT fk_r24_export_events_job
        FOREIGN KEY (job_id)
        REFERENCES rj_stirling_pdf_document_export_jobs_f24 (id)
        ON DELETE CASCADE
);

CREATE INDEX IF NOT EXISTS idx_r24_export_events_tenant_job
    ON rj_stirling_pdf_document_export_events_f24 (tenant_id, job_id, created_at DESC);

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_document_export_usage_f24 (
    id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(128) NOT NULL,
    job_id VARCHAR(64) NOT NULL,
    operation_type VARCHAR(64) NOT NULL,
    export_format VARCHAR(32) NOT NULL,
    page_count INTEGER NOT NULL DEFAULT 1,
    render_latency_ms BIGINT NOT NULL DEFAULT 0,
    degraded_mode BOOLEAN NOT NULL DEFAULT FALSE,
    actor_id VARCHAR(128) NOT NULL,
    recorded_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE INDEX IF NOT EXISTS idx_r24_export_usage_tenant_recorded
    ON rj_stirling_pdf_document_export_usage_f24 (tenant_id, recorded_at DESC);
