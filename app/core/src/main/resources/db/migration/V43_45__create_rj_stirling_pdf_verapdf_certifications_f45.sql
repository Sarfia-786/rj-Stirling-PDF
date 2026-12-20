-- R43-F45: VeraPDF-Certified PDF/A-1/2b/3b/4
-- PostgreSQL & H2 compatible migration

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_verapdf_certifications_f45 (
    id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(128) NOT NULL,
    idempotency_key VARCHAR(128) NOT NULL,
    document_name VARCHAR(200) NOT NULL,
    pdfa_profile VARCHAR(32) NOT NULL,
    icc_color_profile VARCHAR(32) NOT NULL,
    embed_fonts BOOLEAN NOT NULL DEFAULT TRUE,
    xmp_metadata_sha256 VARCHAR(64) NOT NULL,
    certification_hmac VARCHAR(64) NOT NULL,
    status VARCHAR(32) NOT NULL,
    payload_sha256 VARCHAR(64) NOT NULL,
    version BIGINT NOT NULL DEFAULT 1,
    created_by VARCHAR(128) NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL,
    CONSTRAINT uq_rj_stirling_pdf_verapdf_f45_tenant_idem UNIQUE (tenant_id, idempotency_key),
    CONSTRAINT chk_rj_stirling_pdf_verapdf_f45_profile CHECK (
        pdfa_profile = 'PDFA_1B'
        OR pdfa_profile = 'PDFA_2B'
        OR pdfa_profile = 'PDFA_3B'
        OR pdfa_profile = 'PDFA_4'
    ),
    CONSTRAINT chk_rj_stirling_pdf_verapdf_f45_icc CHECK (
        icc_color_profile = 'SRGB_V4'
        OR icc_color_profile = 'CMYK_FOGRA39'
        OR icc_color_profile = 'GRAY_GAMMA22'
    ),
    CONSTRAINT chk_rj_stirling_pdf_verapdf_f45_status CHECK (
        status = 'PENDING' OR status = 'CERTIFIED' OR status = 'FAILED' OR status = 'REVOKED'
    )
);

CREATE INDEX IF NOT EXISTS idx_rj_stirling_pdf_verapdf_f45_tenant_status
    ON rj_stirling_pdf_verapdf_certifications_f45 (tenant_id, status, updated_at DESC);

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_verapdf_usage_f45 (
    id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(128) NOT NULL,
    certification_id VARCHAR(64),
    operation VARCHAR(64) NOT NULL,
    actor_id VARCHAR(128) NOT NULL,
    idempotency_key VARCHAR(128),
    pdfa_profile VARCHAR(32) NOT NULL,
    http_status INTEGER NOT NULL,
    event_type VARCHAR(160) NOT NULL,
    correlation_id VARCHAR(128) NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
    CONSTRAINT fk_rj_stirling_pdf_verapdf_usage_f45_cert
        FOREIGN KEY (certification_id)
        REFERENCES rj_stirling_pdf_verapdf_certifications_f45 (id)
        ON DELETE CASCADE
);

CREATE INDEX IF NOT EXISTS idx_rj_stirling_pdf_verapdf_usage_f45_tenant_created
    ON rj_stirling_pdf_verapdf_usage_f45 (tenant_id, created_at DESC);
