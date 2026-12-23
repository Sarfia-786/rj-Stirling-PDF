-- R43-F54: Booklet, N-Up, Crop & Print Preflight (Part of #6)
-- Uses ANSI OR syntax in CHECK constraints for H2 2.4.240 compatibility.

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_print_preflights_f54 (
    id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(128) NOT NULL,
    idempotency_key VARCHAR(128) NOT NULL,
    job_name VARCHAR(255) NOT NULL,
    imposition_mode VARCHAR(32) NOT NULL,
    bleed_mm INT NOT NULL,
    color_space VARCHAR(32) NOT NULL,
    min_image_dpi INT NOT NULL,
    preflight_hmac VARCHAR(128) NOT NULL,
    status VARCHAR(32) NOT NULL,
    payload_sha256 VARCHAR(64) NOT NULL,
    version BIGINT NOT NULL DEFAULT 1,
    created_by VARCHAR(128) NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL,
    CONSTRAINT uq_r54_preflight_tenant_idem UNIQUE (tenant_id, idempotency_key),
    CONSTRAINT ck_r54_preflight_imposition_mode CHECK (
        imposition_mode = 'BOOKLET_SADDLE'
        OR imposition_mode = 'NUP_2X1'
        OR imposition_mode = 'NUP_2X2'
        OR imposition_mode = 'CROP_BLEED'
    ),
    CONSTRAINT ck_r54_preflight_bleed_mm CHECK (
        bleed_mm >= 0 AND bleed_mm <= 25
    ),
    CONSTRAINT ck_r54_preflight_color_space CHECK (
        color_space = 'CMYK_PDFX4'
        OR color_space = 'CMYK_PDFX1A'
        OR color_space = 'GRAYSCALE'
        OR color_space = 'SRGB'
    ),
    CONSTRAINT ck_r54_preflight_min_image_dpi CHECK (
        min_image_dpi >= 150 AND min_image_dpi <= 600
    ),
    CONSTRAINT ck_r54_preflight_status CHECK (
        status = 'READY'
        OR status = 'PASSED'
        OR status = 'FAILED'
    ),
    CONSTRAINT ck_r54_preflight_version CHECK (
        version >= 1
    )
);

CREATE INDEX IF NOT EXISTS idx_r54_preflights_tenant_updated
    ON rj_stirling_pdf_print_preflights_f54 (tenant_id, updated_at DESC);

CREATE INDEX IF NOT EXISTS idx_r54_preflights_tenant_status
    ON rj_stirling_pdf_print_preflights_f54 (tenant_id, status);

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_print_preflight_usage_f54 (
    id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(128) NOT NULL,
    preflight_id VARCHAR(64) NOT NULL,
    operation VARCHAR(64) NOT NULL,
    actor_id VARCHAR(128) NOT NULL,
    idempotency_key VARCHAR(128),
    min_image_dpi INT NOT NULL,
    http_status INT NOT NULL,
    event_type VARCHAR(64) NOT NULL,
    correlation_id VARCHAR(128) NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
    CONSTRAINT fk_r54_usage_preflight
        FOREIGN KEY (preflight_id)
        REFERENCES rj_stirling_pdf_print_preflights_f54 (id)
        ON DELETE CASCADE,
    CONSTRAINT ck_r54_usage_min_image_dpi CHECK (
        min_image_dpi >= 150 AND min_image_dpi <= 600
    )
);

CREATE INDEX IF NOT EXISTS idx_r54_usage_tenant_preflight_created
    ON rj_stirling_pdf_print_preflight_usage_f54 (tenant_id, preflight_id, created_at DESC);
