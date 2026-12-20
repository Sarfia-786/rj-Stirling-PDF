-- R43-F77: Custom Stamp, QR & Seal Library (Part of #6)
-- Compatible with H2 2.4.240 and PostgreSQL (ANSI OR CHECK constraints).

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_stamp_qr_library_f77 (
    id VARCHAR(128) PRIMARY KEY,
    tenant_id VARCHAR(128) NOT NULL,
    idempotency_key VARCHAR(255) NOT NULL,
    asset_name VARCHAR(255) NOT NULL,
    asset_type VARCHAR(64) NOT NULL,
    payload_template VARCHAR(2048) NOT NULL,
    opacity_percent INT NOT NULL,
    include_timestamp BOOLEAN NOT NULL DEFAULT FALSE,
    seal_hmac VARCHAR(128) NOT NULL,
    status VARCHAR(32) NOT NULL,
    payload_sha256 VARCHAR(64) NOT NULL,
    version BIGINT NOT NULL DEFAULT 1,
    created_by VARCHAR(128) NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL,
    CONSTRAINT uq_r77_stamp_qr_tenant_idem UNIQUE (tenant_id, idempotency_key),
    CONSTRAINT chk_r77_stamp_qr_asset_type CHECK (
        asset_type = 'RUBBER_STAMP'
        OR asset_type = 'QR_CODE'
        OR asset_type = 'CORPORATE_SEAL'
        OR asset_type = 'WATERMARK'
    ),
    CONSTRAINT chk_r77_stamp_qr_opacity CHECK (
        opacity_percent >= 5 AND opacity_percent <= 100
    ),
    CONSTRAINT chk_r77_stamp_qr_status CHECK (
        status = 'DRAFT'
        OR status = 'APPROVED'
        OR status = 'DEPRECATED'
        OR status = 'REVOKED'
    )
);

CREATE INDEX IF NOT EXISTS idx_r77_stamp_qr_tenant_status
    ON rj_stirling_pdf_stamp_qr_library_f77 (tenant_id, status);

CREATE INDEX IF NOT EXISTS idx_r77_stamp_qr_tenant_created
    ON rj_stirling_pdf_stamp_qr_library_f77 (tenant_id, created_at);

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_stamp_qr_usage_f77 (
    id VARCHAR(128) PRIMARY KEY,
    tenant_id VARCHAR(128) NOT NULL,
    asset_id VARCHAR(128) NOT NULL,
    operation VARCHAR(64) NOT NULL,
    actor_id VARCHAR(128) NOT NULL,
    idempotency_key VARCHAR(255),
    opacity_percent INT NOT NULL,
    http_status INT NOT NULL,
    event_type VARCHAR(64) NOT NULL,
    correlation_id VARCHAR(128) NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
    CONSTRAINT fk_r77_stamp_qr_usage_asset
        FOREIGN KEY (asset_id)
        REFERENCES rj_stirling_pdf_stamp_qr_library_f77 (id)
        ON DELETE CASCADE
);

CREATE INDEX IF NOT EXISTS idx_r77_stamp_qr_usage_tenant_created
    ON rj_stirling_pdf_stamp_qr_usage_f77 (tenant_id, created_at);

CREATE INDEX IF NOT EXISTS idx_r77_stamp_qr_usage_asset
    ON rj_stirling_pdf_stamp_qr_usage_f77 (tenant_id, asset_id);
