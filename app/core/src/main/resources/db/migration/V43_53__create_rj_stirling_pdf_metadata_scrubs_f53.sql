-- R43-F53: Metadata, XMP, JS & Embedded-File Scrub
-- PostgreSQL & H2 compatible migration

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_metadata_scrubs_f53 (
    id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(128) NOT NULL,
    idempotency_key VARCHAR(128) NOT NULL,
    profile_name VARCHAR(200) NOT NULL,
    strip_xmp BOOLEAN NOT NULL DEFAULT TRUE,
    strip_javascript BOOLEAN NOT NULL DEFAULT TRUE,
    strip_embedded_files BOOLEAN NOT NULL DEFAULT TRUE,
    strip_annotations BOOLEAN NOT NULL DEFAULT FALSE,
    scrub_level VARCHAR(32) NOT NULL,
    scrub_proof_hmac VARCHAR(64) NOT NULL,
    status VARCHAR(32) NOT NULL,
    payload_sha256 VARCHAR(64) NOT NULL,
    version BIGINT NOT NULL DEFAULT 1,
    created_by VARCHAR(128) NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL,
    CONSTRAINT uq_rj_stirling_pdf_scrub_f53_tenant_idem UNIQUE (tenant_id, idempotency_key),
    CONSTRAINT chk_rj_stirling_pdf_scrub_f53_level CHECK (
        scrub_level = 'STANDARD'
        OR scrub_level = 'PARANOID'
        OR scrub_level = 'FORENSIC_ZERO'
    ),
    CONSTRAINT chk_rj_stirling_pdf_scrub_f53_status CHECK (
        status = 'ACTIVE' OR status = 'VERIFIED' OR status = 'REVOKED'
    )
);

CREATE INDEX IF NOT EXISTS idx_rj_stirling_pdf_scrub_f53_tenant_status
    ON rj_stirling_pdf_metadata_scrubs_f53 (tenant_id, status, updated_at DESC);

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_metadata_scrub_usage_f53 (
    id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(128) NOT NULL,
    scrub_id VARCHAR(64),
    operation VARCHAR(64) NOT NULL,
    actor_id VARCHAR(128) NOT NULL,
    idempotency_key VARCHAR(128),
    flags_enabled_count INTEGER NOT NULL DEFAULT 3,
    http_status INTEGER NOT NULL,
    event_type VARCHAR(160) NOT NULL,
    correlation_id VARCHAR(128) NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
    CONSTRAINT fk_rj_stirling_pdf_scrub_usage_f53_scrub
        FOREIGN KEY (scrub_id)
        REFERENCES rj_stirling_pdf_metadata_scrubs_f53 (id)
        ON DELETE CASCADE
);

CREATE INDEX IF NOT EXISTS idx_rj_stirling_pdf_scrub_usage_f53_tenant_created
    ON rj_stirling_pdf_metadata_scrub_usage_f53 (tenant_id, created_at DESC);
