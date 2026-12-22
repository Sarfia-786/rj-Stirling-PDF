-- R43-F47: R33 Pre-Sign AcroForm & LTV Prep (Part of #6)
-- PostgreSQL & H2 compatible migration

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_ltv_prep_jobs_f47 (
    id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(128) NOT NULL,
    idempotency_key VARCHAR(128) NOT NULL,
    document_name VARCHAR(200) NOT NULL,
    signature_field_count INTEGER NOT NULL,
    pades_level VARCHAR(32) NOT NULL,
    tsa_profile VARCHAR(32) NOT NULL,
    embed_dss_revocation BOOLEAN NOT NULL DEFAULT TRUE,
    prep_digest_hmac VARCHAR(64) NOT NULL,
    status VARCHAR(32) NOT NULL,
    payload_sha256 VARCHAR(64) NOT NULL,
    version BIGINT NOT NULL DEFAULT 1,
    created_by VARCHAR(128) NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL,
    CONSTRAINT uq_rj_stirling_pdf_ltv_prep_f47_tenant_idem UNIQUE (tenant_id, idempotency_key),
    CONSTRAINT chk_rj_stirling_pdf_ltv_prep_f47_sig_count CHECK (
        signature_field_count >= 1 AND signature_field_count <= 50
    ),
    CONSTRAINT chk_rj_stirling_pdf_ltv_prep_f47_pades CHECK (
        pades_level = 'B_B'
        OR pades_level = 'B_T'
        OR pades_level = 'B_LT'
        OR pades_level = 'B_LTA'
    ),
    CONSTRAINT chk_rj_stirling_pdf_ltv_prep_f47_tsa CHECK (
        tsa_profile = 'RFC3161_SHA256'
        OR tsa_profile = 'RFC3161_SHA384'
        OR tsa_profile = 'RFC3161_SHA512'
    ),
    CONSTRAINT chk_rj_stirling_pdf_ltv_prep_f47_status CHECK (
        status = 'READY' OR status = 'PREPARED' OR status = 'LOCKED' OR status = 'REVOKED'
    )
);

CREATE INDEX IF NOT EXISTS idx_rj_stirling_pdf_ltv_prep_f47_tenant_status
    ON rj_stirling_pdf_ltv_prep_jobs_f47 (tenant_id, status, updated_at DESC);

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_ltv_prep_usage_f47 (
    id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(128) NOT NULL,
    prep_job_id VARCHAR(64),
    operation VARCHAR(64) NOT NULL,
    actor_id VARCHAR(128) NOT NULL,
    idempotency_key VARCHAR(128),
    signature_field_count INTEGER NOT NULL,
    http_status INTEGER NOT NULL,
    event_type VARCHAR(160) NOT NULL,
    correlation_id VARCHAR(128) NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
    CONSTRAINT fk_rj_stirling_pdf_ltv_prep_usage_f47_job
        FOREIGN KEY (prep_job_id)
        REFERENCES rj_stirling_pdf_ltv_prep_jobs_f47 (id)
        ON DELETE CASCADE
);

CREATE INDEX IF NOT EXISTS idx_rj_stirling_pdf_ltv_prep_usage_f47_tenant_created
    ON rj_stirling_pdf_ltv_prep_usage_f47 (tenant_id, created_at DESC);
