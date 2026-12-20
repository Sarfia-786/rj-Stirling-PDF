-- R43-F46: R35 Dynamic VDR Watermark & Stego
-- PostgreSQL & H2 compatible migration

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_vdr_watermarks_f46 (
    id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(128) NOT NULL,
    idempotency_key VARCHAR(128) NOT NULL,
    deal_room_id VARCHAR(128) NOT NULL,
    viewer_email VARCHAR(200) NOT NULL,
    watermark_template VARCHAR(256) NOT NULL,
    opacity_pct INTEGER NOT NULL,
    stego_mode VARCHAR(32) NOT NULL,
    forensic_token_hmac VARCHAR(64) NOT NULL,
    status VARCHAR(32) NOT NULL,
    payload_sha256 VARCHAR(64) NOT NULL,
    version BIGINT NOT NULL DEFAULT 1,
    created_by VARCHAR(128) NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL,
    CONSTRAINT uq_rj_stirling_pdf_vdr_f46_tenant_idem UNIQUE (tenant_id, idempotency_key),
    CONSTRAINT chk_rj_stirling_pdf_vdr_f46_opacity CHECK (
        opacity_pct >= 5 AND opacity_pct <= 100
    ),
    CONSTRAINT chk_rj_stirling_pdf_vdr_f46_stego CHECK (
        stego_mode = 'LSB_IMAGE'
        OR stego_mode = 'GLYPH_MICROSHIFT'
        OR stego_mode = 'HYBRID_FORENSIC'
    ),
    CONSTRAINT chk_rj_stirling_pdf_vdr_f46_status CHECK (
        status = 'ACTIVE' OR status = 'REVOKED' OR status = 'EXPIRED'
    )
);

CREATE INDEX IF NOT EXISTS idx_rj_stirling_pdf_vdr_f46_tenant_status
    ON rj_stirling_pdf_vdr_watermarks_f46 (tenant_id, status, updated_at DESC);

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_vdr_usage_f46 (
    id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(128) NOT NULL,
    watermark_id VARCHAR(64),
    operation VARCHAR(64) NOT NULL,
    actor_id VARCHAR(128) NOT NULL,
    idempotency_key VARCHAR(128),
    opacity_pct INTEGER NOT NULL DEFAULT 30,
    http_status INTEGER NOT NULL,
    event_type VARCHAR(160) NOT NULL,
    correlation_id VARCHAR(128) NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
    CONSTRAINT fk_rj_stirling_pdf_vdr_usage_f46_wm
        FOREIGN KEY (watermark_id)
        REFERENCES rj_stirling_pdf_vdr_watermarks_f46 (id)
        ON DELETE CASCADE
);

CREATE INDEX IF NOT EXISTS idx_rj_stirling_pdf_vdr_usage_f46_tenant_created
    ON rj_stirling_pdf_vdr_usage_f46 (tenant_id, created_at DESC);
