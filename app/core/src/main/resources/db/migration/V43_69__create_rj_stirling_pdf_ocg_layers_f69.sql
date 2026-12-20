-- R43-F69: Vector-to-CAD / Layer (OCG) Manager (Part of #6)
-- PostgreSQL & H2 compatible migration

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_ocg_layers_f69 (
    id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(128) NOT NULL,
    idempotency_key VARCHAR(128) NOT NULL,
    blueprint_name VARCHAR(200) NOT NULL,
    export_format VARCHAR(32) NOT NULL,
    layer_count INTEGER NOT NULL,
    preserve_scale_units BOOLEAN NOT NULL DEFAULT TRUE,
    flatten_hidden_layers BOOLEAN NOT NULL DEFAULT FALSE,
    ocg_hmac VARCHAR(64) NOT NULL,
    status VARCHAR(32) NOT NULL,
    payload_sha256 VARCHAR(64) NOT NULL,
    version BIGINT NOT NULL DEFAULT 1,
    created_by VARCHAR(128) NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL,
    CONSTRAINT uq_rj_stirling_pdf_ocg_layers_f69_tenant_idem UNIQUE (tenant_id, idempotency_key),
    CONSTRAINT chk_rj_stirling_pdf_ocg_layers_f69_format CHECK (
        export_format = 'DXF_R2018'
        OR export_format = 'SVG_11'
        OR export_format = 'PDF_OCG_FILTERED'
    ),
    CONSTRAINT chk_rj_stirling_pdf_ocg_layers_f69_count CHECK (
        layer_count >= 1 AND layer_count <= 500
    ),
    CONSTRAINT chk_rj_stirling_pdf_ocg_layers_f69_status CHECK (
        status = 'DRAFT' OR status = 'EXPORTED' OR status = 'VERIFIED' OR status = 'ARCHIVED'
    )
);

CREATE INDEX IF NOT EXISTS idx_rj_stirling_pdf_ocg_layers_f69_tenant_status
    ON rj_stirling_pdf_ocg_layers_f69 (tenant_id, status, updated_at DESC);

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_ocg_layer_usage_f69 (
    id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(128) NOT NULL,
    layer_id VARCHAR(64),
    operation VARCHAR(64) NOT NULL,
    actor_id VARCHAR(128) NOT NULL,
    idempotency_key VARCHAR(128),
    layer_count INTEGER NOT NULL DEFAULT 0,
    http_status INTEGER NOT NULL,
    event_type VARCHAR(160) NOT NULL,
    correlation_id VARCHAR(128) NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
    CONSTRAINT fk_rj_stirling_pdf_ocg_layer_usage_f69_layer
        FOREIGN KEY (layer_id)
        REFERENCES rj_stirling_pdf_ocg_layers_f69 (id)
        ON DELETE CASCADE
);

CREATE INDEX IF NOT EXISTS idx_rj_stirling_pdf_ocg_layer_usage_f69_tenant_created
    ON rj_stirling_pdf_ocg_layer_usage_f69 (tenant_id, created_at DESC);
