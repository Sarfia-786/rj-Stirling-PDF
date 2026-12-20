-- R43-F50: Deep Compression MRC + JBIG2/JPEG2K (Part of #6)
-- Uses ANSI OR predicates in CHECK constraints for H2 2.4.240 and PostgreSQL compatibility.

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_deep_compression_jobs_f50 (
    id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(128) NOT NULL,
    idempotency_key VARCHAR(128) NOT NULL,
    document_name VARCHAR(255) NOT NULL,
    codec_profile VARCHAR(64) NOT NULL,
    target_dpi INTEGER NOT NULL,
    quality_pct INTEGER NOT NULL,
    preserve_text_layer BOOLEAN NOT NULL DEFAULT TRUE,
    source_bytes BIGINT NOT NULL,
    compression_hmac VARCHAR(128) NOT NULL,
    status VARCHAR(32) NOT NULL,
    payload_sha256 VARCHAR(64) NOT NULL,
    version INTEGER NOT NULL DEFAULT 1,
    created_by VARCHAR(128) NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT uq_r50_jobs_tenant_idem UNIQUE (tenant_id, idempotency_key),
    CONSTRAINT ck_r50_codec_profile CHECK (
        codec_profile = 'MRC_JBIG2_LOSSLESS'
        OR codec_profile = 'MRC_JPEG2K_BALANCED'
        OR codec_profile = 'JBIG2_SYMBOL_DICT'
        OR codec_profile = 'JPEG2K_HIGH_RATIO'
    ),
    CONSTRAINT ck_r50_target_dpi CHECK (target_dpi >= 72 AND target_dpi <= 600),
    CONSTRAINT ck_r50_quality_pct CHECK (quality_pct >= 20 AND quality_pct <= 100),
    CONSTRAINT ck_r50_source_bytes CHECK (source_bytes >= 1),
    CONSTRAINT ck_r50_status CHECK (
        status = 'QUEUED'
        OR status = 'COMPRESSED'
        OR status = 'VERIFIED'
        OR status = 'FAILED'
    ),
    CONSTRAINT ck_r50_version CHECK (version >= 1)
);

CREATE INDEX IF NOT EXISTS idx_r50_jobs_tenant_created
    ON rj_stirling_pdf_deep_compression_jobs_f50 (tenant_id, created_at);

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_deep_compression_usage_f50 (
    id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(128) NOT NULL,
    job_id VARCHAR(64) NOT NULL,
    operation VARCHAR(64) NOT NULL,
    actor_id VARCHAR(128) NOT NULL,
    idempotency_key VARCHAR(128),
    source_bytes BIGINT NOT NULL DEFAULT 0,
    http_status INTEGER NOT NULL,
    event_type VARCHAR(128) NOT NULL,
    correlation_id VARCHAR(128) NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT fk_r50_usage_job FOREIGN KEY (job_id)
        REFERENCES rj_stirling_pdf_deep_compression_jobs_f50 (id)
        ON DELETE CASCADE,
    CONSTRAINT ck_r50_usage_source_bytes CHECK (source_bytes >= 0),
    CONSTRAINT ck_r50_usage_http_status CHECK (http_status >= 100 AND http_status <= 599)
);

CREATE INDEX IF NOT EXISTS idx_r50_usage_tenant_created
    ON rj_stirling_pdf_deep_compression_usage_f50 (tenant_id, created_at);

CREATE INDEX IF NOT EXISTS idx_r50_usage_tenant_job
    ON rj_stirling_pdf_deep_compression_usage_f50 (tenant_id, job_id);
