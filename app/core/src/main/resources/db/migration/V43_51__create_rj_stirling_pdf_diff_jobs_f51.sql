-- R43-F51: Pixel + Structural PDF Diff Comparator
-- PostgreSQL & H2 compatible migration

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_diff_jobs_f51 (
    id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(128) NOT NULL,
    idempotency_key VARCHAR(128) NOT NULL,
    baseline_doc_sha256 VARCHAR(64) NOT NULL,
    candidate_doc_sha256 VARCHAR(64) NOT NULL,
    diff_mode VARCHAR(32) NOT NULL,
    render_dpi INTEGER NOT NULL,
    tolerance_pct INTEGER NOT NULL,
    diff_report_hmac VARCHAR(64) NOT NULL,
    status VARCHAR(32) NOT NULL,
    payload_sha256 VARCHAR(64) NOT NULL,
    version BIGINT NOT NULL DEFAULT 1,
    created_by VARCHAR(128) NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL,
    CONSTRAINT uq_rj_stirling_pdf_diff_f51_tenant_idem UNIQUE (tenant_id, idempotency_key),
    CONSTRAINT chk_rj_stirling_pdf_diff_f51_mode CHECK (
        diff_mode = 'PIXEL_ONLY'
        OR diff_mode = 'STRUCTURAL_DOM'
        OR diff_mode = 'HYBRID_PIXEL_STRUCTURAL'
    ),
    CONSTRAINT chk_rj_stirling_pdf_diff_f51_dpi CHECK (
        render_dpi >= 72 AND render_dpi <= 600
    ),
    CONSTRAINT chk_rj_stirling_pdf_diff_f51_tol CHECK (
        tolerance_pct >= 0 AND tolerance_pct <= 25
    ),
    CONSTRAINT chk_rj_stirling_pdf_diff_f51_status CHECK (
        status = 'QUEUED' OR status = 'DIFFED' OR status = 'CLEAN' OR status = 'CHANGED'
    )
);

CREATE INDEX IF NOT EXISTS idx_rj_stirling_pdf_diff_f51_tenant_status
    ON rj_stirling_pdf_diff_jobs_f51 (tenant_id, status, updated_at DESC);

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_diff_usage_f51 (
    id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(128) NOT NULL,
    diff_job_id VARCHAR(64),
    operation VARCHAR(64) NOT NULL,
    actor_id VARCHAR(128) NOT NULL,
    idempotency_key VARCHAR(128),
    render_dpi INTEGER NOT NULL DEFAULT 150,
    http_status INTEGER NOT NULL,
    event_type VARCHAR(160) NOT NULL,
    correlation_id VARCHAR(128) NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
    CONSTRAINT fk_rj_stirling_pdf_diff_usage_f51_job
        FOREIGN KEY (diff_job_id)
        REFERENCES rj_stirling_pdf_diff_jobs_f51 (id)
        ON DELETE CASCADE
);

CREATE INDEX IF NOT EXISTS idx_rj_stirling_pdf_diff_usage_f51_tenant_created
    ON rj_stirling_pdf_diff_usage_f51 (tenant_id, created_at DESC);
