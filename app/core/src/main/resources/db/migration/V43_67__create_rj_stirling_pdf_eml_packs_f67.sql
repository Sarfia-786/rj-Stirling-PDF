-- R43-F67: Portfolio Attachment & Email EML Pack (Part of #6)
-- ANSI OR syntax in CHECK constraints for H2 2.4.240 and PostgreSQL compatibility.

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_eml_packs_f67 (
    id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(128) NOT NULL,
    idempotency_key VARCHAR(128) NOT NULL,
    pack_name VARCHAR(256) NOT NULL,
    source_format VARCHAR(32) NOT NULL
        CHECK (
            source_format = 'EML'
            OR source_format = 'MSG'
            OR source_format = 'MBOX'
            OR source_format = 'MIME_BUNDLE'
        ),
    attachment_count INTEGER NOT NULL DEFAULT 0
        CHECK (attachment_count >= 0 AND attachment_count <= 500),
    embed_attachments_as_pdfa3 BOOLEAN NOT NULL DEFAULT TRUE,
    strip_tracking_pixels BOOLEAN NOT NULL DEFAULT TRUE,
    pack_hmac VARCHAR(128) NOT NULL,
    status VARCHAR(32) NOT NULL DEFAULT 'DRAFT'
        CHECK (
            status = 'DRAFT'
            OR status = 'PACKAGED'
            OR status = 'SEALED'
            OR status = 'ARCHIVED'
        ),
    payload_sha256 VARCHAR(64) NOT NULL,
    version BIGINT NOT NULL DEFAULT 1,
    created_by VARCHAR(128) NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT uq_rj_stirling_pdf_eml_packs_f67_tenant_idem
        UNIQUE (tenant_id, idempotency_key)
);

CREATE INDEX IF NOT EXISTS idx_rj_stirling_pdf_eml_packs_f67_tenant_status
    ON rj_stirling_pdf_eml_packs_f67 (tenant_id, status);

CREATE INDEX IF NOT EXISTS idx_rj_stirling_pdf_eml_packs_f67_tenant_created
    ON rj_stirling_pdf_eml_packs_f67 (tenant_id, created_at);

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_eml_pack_usage_f67 (
    id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(128) NOT NULL,
    pack_id VARCHAR(64) NOT NULL,
    operation VARCHAR(64) NOT NULL,
    actor_id VARCHAR(128) NOT NULL,
    idempotency_key VARCHAR(128),
    attachment_count INTEGER NOT NULL DEFAULT 0
        CHECK (attachment_count >= 0 AND attachment_count <= 500),
    http_status INTEGER NOT NULL,
    event_type VARCHAR(64) NOT NULL,
    correlation_id VARCHAR(128) NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT fk_rj_stirling_pdf_eml_pack_usage_f67_pack
        FOREIGN KEY (pack_id)
        REFERENCES rj_stirling_pdf_eml_packs_f67 (id)
        ON DELETE CASCADE
);

CREATE INDEX IF NOT EXISTS idx_rj_stirling_pdf_eml_pack_usage_f67_pack
    ON rj_stirling_pdf_eml_pack_usage_f67 (pack_id, created_at);

CREATE INDEX IF NOT EXISTS idx_rj_stirling_pdf_eml_pack_usage_f67_tenant
    ON rj_stirling_pdf_eml_pack_usage_f67 (tenant_id, created_at);
