-- R43-F41: Irreversible Stream+Raster Redact
-- PostgreSQL & H2 compatible migration

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_stream_raster_redactions_f41 (
    id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(128) NOT NULL,
    idempotency_key VARCHAR(128) NOT NULL,
    document_name VARCHAR(200) NOT NULL,
    source_doc_sha256 VARCHAR(64) NOT NULL,
    redaction_mode VARCHAR(32) NOT NULL,
    raster_dpi INTEGER NOT NULL,
    regions_json TEXT NOT NULL,
    attestation_hmac VARCHAR(64) NOT NULL,
    status VARCHAR(32) NOT NULL,
    payload_sha256 VARCHAR(64) NOT NULL,
    version BIGINT NOT NULL DEFAULT 1,
    created_by VARCHAR(128) NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL,
    CONSTRAINT uq_rj_stirling_pdf_redact_f41_tenant_idem UNIQUE (tenant_id, idempotency_key),
    CONSTRAINT chk_rj_stirling_pdf_redact_f41_mode CHECK (
        redaction_mode = 'STREAM_AND_RASTER'
        OR redaction_mode = 'RASTER_ONLY'
        OR redaction_mode = 'GLYPH_PURGE'
    ),
    CONSTRAINT chk_rj_stirling_pdf_redact_f41_dpi CHECK (
        raster_dpi >= 150 AND raster_dpi <= 600
    ),
    CONSTRAINT chk_rj_stirling_pdf_redact_f41_status CHECK (
        status = 'QUEUED' OR status = 'REDACTED' OR status = 'VERIFIED' OR status = 'REVOKED'
    )
);

CREATE INDEX IF NOT EXISTS idx_rj_stirling_pdf_redact_f41_tenant_status
    ON rj_stirling_pdf_stream_raster_redactions_f41 (tenant_id, status, updated_at DESC);

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_stream_raster_usage_f41 (
    id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(128) NOT NULL,
    redaction_id VARCHAR(64),
    operation VARCHAR(64) NOT NULL,
    actor_id VARCHAR(128) NOT NULL,
    idempotency_key VARCHAR(128),
    raster_dpi INTEGER NOT NULL DEFAULT 300,
    http_status INTEGER NOT NULL,
    event_type VARCHAR(160) NOT NULL,
    correlation_id VARCHAR(128) NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
    CONSTRAINT fk_rj_stirling_pdf_redact_usage_f41_red
        FOREIGN KEY (redaction_id)
        REFERENCES rj_stirling_pdf_stream_raster_redactions_f41 (id)
        ON DELETE CASCADE
);

CREATE INDEX IF NOT EXISTS idx_rj_stirling_pdf_redact_usage_f41_tenant_created
    ON rj_stirling_pdf_stream_raster_usage_f41 (tenant_id, created_at DESC);
