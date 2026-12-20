-- R43-F71: R30/R05 Slide & Web-Asset PDF Importer
-- PostgreSQL & H2 compatible migration

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_slide_web_imports_f71 (
    id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(128) NOT NULL,
    idempotency_key VARCHAR(128) NOT NULL,
    job_name VARCHAR(200) NOT NULL,
    source_type VARCHAR(32) NOT NULL,
    source_uri VARCHAR(512) NOT NULL,
    render_dpi INTEGER NOT NULL,
    preserve_hyperlinks BOOLEAN NOT NULL DEFAULT TRUE,
    import_hmac VARCHAR(64) NOT NULL,
    status VARCHAR(32) NOT NULL,
    payload_sha256 VARCHAR(64) NOT NULL,
    version BIGINT NOT NULL DEFAULT 1,
    created_by VARCHAR(128) NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL,
    CONSTRAINT uq_rj_stirling_pdf_swi_f71_tenant_idem UNIQUE (tenant_id, idempotency_key),
    CONSTRAINT chk_rj_stirling_pdf_swi_f71_src CHECK (
        source_type = 'GOOGLE_SLIDES'
        OR source_type = 'PPTX_ARCHIVE'
        OR source_type = 'HTML_URL'
        OR source_type = 'FIGMA_EXPORT'
    ),
    CONSTRAINT chk_rj_stirling_pdf_swi_f71_dpi CHECK (
        render_dpi >= 72 AND render_dpi <= 600
    ),
    CONSTRAINT chk_rj_stirling_pdf_swi_f71_status CHECK (
        status = 'QUEUED' OR status = 'IMPORTING' OR status = 'COMPLETED' OR status = 'FAILED'
    )
);

CREATE INDEX IF NOT EXISTS idx_rj_stirling_pdf_swi_f71_tenant_status
    ON rj_stirling_pdf_slide_web_imports_f71 (tenant_id, status, updated_at DESC);

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_slide_web_usage_f71 (
    id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(128) NOT NULL,
    job_id VARCHAR(64),
    operation VARCHAR(64) NOT NULL,
    actor_id VARCHAR(128) NOT NULL,
    idempotency_key VARCHAR(128),
    render_dpi INTEGER NOT NULL DEFAULT 150,
    http_status INTEGER NOT NULL,
    event_type VARCHAR(160) NOT NULL,
    correlation_id VARCHAR(128) NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
    CONSTRAINT fk_rj_stirling_pdf_swi_usage_f71_job
        FOREIGN KEY (job_id)
        REFERENCES rj_stirling_pdf_slide_web_imports_f71 (id)
        ON DELETE CASCADE
);

CREATE INDEX IF NOT EXISTS idx_rj_stirling_pdf_swi_usage_f71_tenant_created
    ON rj_stirling_pdf_slide_web_usage_f71 (tenant_id, created_at DESC);
