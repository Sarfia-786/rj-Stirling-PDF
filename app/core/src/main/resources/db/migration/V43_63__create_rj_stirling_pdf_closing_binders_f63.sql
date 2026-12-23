-- R43-F63: Portfolio & Closing-Binder Assembler (Part of #6)
-- Uses ANSI OR predicates in CHECK constraints for H2 2.4.240 and PostgreSQL compatibility.

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_closing_binders_f63 (
    id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(128) NOT NULL,
    idempotency_key VARCHAR(128) NOT NULL,
    binder_title VARCHAR(255) NOT NULL,
    binder_mode VARCHAR(64) NOT NULL,
    document_count INTEGER NOT NULL,
    include_bates_index BOOLEAN NOT NULL DEFAULT TRUE,
    include_cover_tabs BOOLEAN NOT NULL DEFAULT TRUE,
    manifest_hmac VARCHAR(128) NOT NULL,
    status VARCHAR(32) NOT NULL,
    payload_sha256 VARCHAR(64) NOT NULL,
    version INTEGER NOT NULL DEFAULT 1,
    created_by VARCHAR(128) NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT uq_r63_closing_binders_tenant_idem UNIQUE (tenant_id, idempotency_key),
    CONSTRAINT ck_r63_binder_mode CHECK (
        binder_mode = 'PDF_PORTFOLIO'
        OR binder_mode = 'MERGED_INDEXED'
        OR binder_mode = 'HYPERLINKED_ZIP'
    ),
    CONSTRAINT ck_r63_document_count CHECK (
        document_count >= 1 AND document_count <= 2000
    ),
    CONSTRAINT ck_r63_status CHECK (
        status = 'DRAFT'
        OR status = 'ASSEMBLED'
        OR status = 'SEALED'
        OR status = 'ARCHIVED'
    ),
    CONSTRAINT ck_r63_version CHECK (version >= 1)
);

CREATE INDEX IF NOT EXISTS idx_r63_closing_binders_tenant_created
    ON rj_stirling_pdf_closing_binders_f63 (tenant_id, created_at);

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_closing_binder_usage_f63 (
    id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(128) NOT NULL,
    binder_id VARCHAR(64) NOT NULL,
    operation VARCHAR(64) NOT NULL,
    actor_id VARCHAR(128) NOT NULL,
    idempotency_key VARCHAR(128),
    document_count INTEGER NOT NULL DEFAULT 0,
    http_status INTEGER NOT NULL,
    event_type VARCHAR(128) NOT NULL,
    correlation_id VARCHAR(128) NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT fk_r63_usage_binder FOREIGN KEY (binder_id)
        REFERENCES rj_stirling_pdf_closing_binders_f63 (id)
        ON DELETE CASCADE,
    CONSTRAINT ck_r63_usage_document_count CHECK (
        document_count >= 0 AND document_count <= 2000
    ),
    CONSTRAINT ck_r63_usage_http_status CHECK (
        http_status >= 100 AND http_status <= 599
    )
);

CREATE INDEX IF NOT EXISTS idx_r63_usage_tenant_created
    ON rj_stirling_pdf_closing_binder_usage_f63 (tenant_id, created_at);

CREATE INDEX IF NOT EXISTS idx_r63_usage_tenant_binder
    ON rj_stirling_pdf_closing_binder_usage_f63 (tenant_id, binder_id);
