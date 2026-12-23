-- R43-F66: Multi-Page Blank, Skew & Dupe Cleaner
-- PostgreSQL & H2 compatible migration

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_page_cleaners_f66 (
    id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(128) NOT NULL,
    idempotency_key VARCHAR(128) NOT NULL,
    profile_name VARCHAR(200) NOT NULL,
    blank_threshold_pct INTEGER NOT NULL,
    max_skew_degrees INTEGER NOT NULL,
    dedup_mode VARCHAR(32) NOT NULL,
    drop_blank_pages BOOLEAN NOT NULL DEFAULT TRUE,
    cleanup_hmac VARCHAR(64) NOT NULL,
    status VARCHAR(32) NOT NULL,
    payload_sha256 VARCHAR(64) NOT NULL,
    version BIGINT NOT NULL DEFAULT 1,
    created_by VARCHAR(128) NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL,
    CONSTRAINT uq_rj_stirling_pdf_pc_f66_tenant_idem UNIQUE (tenant_id, idempotency_key),
    CONSTRAINT chk_rj_stirling_pdf_pc_f66_blank CHECK (
        blank_threshold_pct >= 1 AND blank_threshold_pct <= 100
    ),
    CONSTRAINT chk_rj_stirling_pdf_pc_f66_skew CHECK (
        max_skew_degrees >= 1 AND max_skew_degrees <= 45
    ),
    CONSTRAINT chk_rj_stirling_pdf_pc_f66_dedup CHECK (
        dedup_mode = 'EXACT_SHA256'
        OR dedup_mode = 'PERCEPTUAL_PHASH'
        OR dedup_mode = 'DISABLED'
    ),
    CONSTRAINT chk_rj_stirling_pdf_pc_f66_status CHECK (
        status = 'DRAFT' OR status = 'ACTIVE' OR status = 'COMPLETED' OR status = 'ARCHIVED'
    )
);

CREATE INDEX IF NOT EXISTS idx_rj_stirling_pdf_pc_f66_tenant_status
    ON rj_stirling_pdf_page_cleaners_f66 (tenant_id, status, updated_at DESC);

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_page_cleaner_usage_f66 (
    id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(128) NOT NULL,
    profile_id VARCHAR(64),
    operation VARCHAR(64) NOT NULL,
    actor_id VARCHAR(128) NOT NULL,
    idempotency_key VARCHAR(128),
    blank_threshold_pct INTEGER NOT NULL DEFAULT 95,
    http_status INTEGER NOT NULL,
    event_type VARCHAR(160) NOT NULL,
    correlation_id VARCHAR(128) NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
    CONSTRAINT fk_rj_stirling_pdf_pc_usage_f66_prof
        FOREIGN KEY (profile_id)
        REFERENCES rj_stirling_pdf_page_cleaners_f66 (id)
        ON DELETE CASCADE
);

CREATE INDEX IF NOT EXISTS idx_rj_stirling_pdf_pc_usage_f66_tenant_created
    ON rj_stirling_pdf_page_cleaner_usage_f66 (tenant_id, created_at DESC);
