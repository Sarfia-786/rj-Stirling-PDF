-- R43-F55: Interactive AcroForm Builder & Flatten (Part of #6)
-- Uses ANSI OR predicates in CHECK constraints for H2 2.4.240 and PostgreSQL compatibility.

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_acroform_templates_f55 (
    id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(128) NOT NULL,
    idempotency_key VARCHAR(128) NOT NULL,
    form_name VARCHAR(255) NOT NULL,
    field_count INTEGER NOT NULL,
    flatten_mode VARCHAR(64) NOT NULL,
    enable_calculation_js BOOLEAN NOT NULL DEFAULT FALSE,
    schema_sha256 VARCHAR(64) NOT NULL,
    form_hmac VARCHAR(128) NOT NULL,
    status VARCHAR(32) NOT NULL,
    payload_sha256 VARCHAR(64) NOT NULL,
    version INTEGER NOT NULL DEFAULT 1,
    created_by VARCHAR(128) NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT uq_r55_templates_tenant_idem UNIQUE (tenant_id, idempotency_key),
    CONSTRAINT ck_r55_field_count CHECK (field_count >= 1 AND field_count <= 500),
    CONSTRAINT ck_r55_flatten_mode CHECK (
        flatten_mode = 'KEEP_INTERACTIVE'
        OR flatten_mode = 'FLATTEN_APPEARANCE'
        OR flatten_mode = 'FLATTEN_RASTER_LOCK'
    ),
    CONSTRAINT ck_r55_status CHECK (
        status = 'DRAFT'
        OR status = 'PUBLISHED'
        OR status = 'FLATTENED'
        OR status = 'ARCHIVED'
    ),
    CONSTRAINT ck_r55_version CHECK (version >= 1)
);

CREATE INDEX IF NOT EXISTS idx_r55_templates_tenant_created
    ON rj_stirling_pdf_acroform_templates_f55 (tenant_id, created_at);

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_acroform_usage_f55 (
    id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(128) NOT NULL,
    form_id VARCHAR(64) NOT NULL,
    operation VARCHAR(64) NOT NULL,
    actor_id VARCHAR(128) NOT NULL,
    idempotency_key VARCHAR(128),
    field_count INTEGER NOT NULL DEFAULT 0,
    http_status INTEGER NOT NULL,
    event_type VARCHAR(128) NOT NULL,
    correlation_id VARCHAR(128) NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT fk_r55_usage_form FOREIGN KEY (form_id)
        REFERENCES rj_stirling_pdf_acroform_templates_f55 (id)
        ON DELETE CASCADE,
    CONSTRAINT ck_r55_usage_field_count CHECK (field_count >= 0 AND field_count <= 500),
    CONSTRAINT ck_r55_usage_http_status CHECK (http_status >= 100 AND http_status <= 599)
);

CREATE INDEX IF NOT EXISTS idx_r55_usage_tenant_created
    ON rj_stirling_pdf_acroform_usage_f55 (tenant_id, created_at);

CREATE INDEX IF NOT EXISTS idx_r55_usage_tenant_form
    ON rj_stirling_pdf_acroform_usage_f55 (tenant_id, form_id);
