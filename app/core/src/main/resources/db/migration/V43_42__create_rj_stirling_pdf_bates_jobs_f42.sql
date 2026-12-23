-- R43-F42: Legal Bates Stamping & Slip-Sheets (Part of #6)
-- Note: ANSI OR syntax is used in CHECK constraints for H2 2.4.240 and PostgreSQL compatibility.

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_bates_jobs_f42 (
    id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(128) NOT NULL,
    idempotency_key VARCHAR(128) NOT NULL,
    matter_code VARCHAR(128) NOT NULL,
    bates_prefix VARCHAR(32) NOT NULL,
    start_number BIGINT NOT NULL CHECK (start_number >= 1),
    page_count INT NOT NULL CHECK (page_count >= 1 AND page_count <= 50000),
    zero_pad_width INT NOT NULL CHECK (zero_pad_width >= 4 AND zero_pad_width <= 12),
    end_bates_label VARCHAR(64) NOT NULL,
    stamp_position VARCHAR(32) NOT NULL CHECK (
        stamp_position = 'TOP_LEFT'
        OR stamp_position = 'TOP_RIGHT'
        OR stamp_position = 'BOTTOM_LEFT'
        OR stamp_position = 'BOTTOM_RIGHT'
    ),
    include_slip_sheets BOOLEAN NOT NULL DEFAULT FALSE,
    custody_hmac VARCHAR(128) NOT NULL,
    status VARCHAR(32) NOT NULL CHECK (
        status = 'QUEUED'
        OR status = 'STAMPED'
        OR status = 'VERIFIED'
        OR status = 'REVOKED'
    ),
    payload_sha256 CHAR(64) NOT NULL,
    version BIGINT NOT NULL DEFAULT 1 CHECK (version >= 1),
    created_by VARCHAR(128) NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL,
    CONSTRAINT uq_rj_stirling_pdf_bates_jobs_f42_tenant_idem
        UNIQUE (tenant_id, idempotency_key)
);

CREATE INDEX IF NOT EXISTS idx_rj_stirling_pdf_bates_jobs_f42_tenant_status
    ON rj_stirling_pdf_bates_jobs_f42 (tenant_id, status, updated_at DESC);

CREATE INDEX IF NOT EXISTS idx_rj_stirling_pdf_bates_jobs_f42_tenant_matter
    ON rj_stirling_pdf_bates_jobs_f42 (tenant_id, matter_code);

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_bates_usage_f42 (
    id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(128) NOT NULL,
    bates_job_id VARCHAR(64) NOT NULL,
    operation VARCHAR(64) NOT NULL,
    actor_id VARCHAR(128) NOT NULL,
    idempotency_key VARCHAR(128),
    page_count INT NOT NULL CHECK (page_count >= 0),
    http_status INT NOT NULL,
    event_type VARCHAR(128) NOT NULL,
    correlation_id VARCHAR(128) NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
    CONSTRAINT fk_rj_stirling_pdf_bates_usage_f42_job
        FOREIGN KEY (bates_job_id)
        REFERENCES rj_stirling_pdf_bates_jobs_f42 (id)
        ON DELETE CASCADE
);

CREATE INDEX IF NOT EXISTS idx_rj_stirling_pdf_bates_usage_f42_tenant_created
    ON rj_stirling_pdf_bates_usage_f42 (tenant_id, created_at DESC);
