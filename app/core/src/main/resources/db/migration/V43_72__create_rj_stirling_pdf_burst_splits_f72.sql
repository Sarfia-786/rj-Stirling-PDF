-- R43-F72: Automated Invoice/Check Burst Splitter (Part of #6)
-- PostgreSQL & H2 2.4.240 compatible migration

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_burst_splits_f72 (
    id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(128) NOT NULL,
    idempotency_key VARCHAR(128) NOT NULL,
    rule_name VARCHAR(200) NOT NULL,
    document_class VARCHAR(32) NOT NULL,
    split_trigger VARCHAR(32) NOT NULL,
    max_pages_per_burst INTEGER NOT NULL,
    extract_vendor_key BOOLEAN NOT NULL DEFAULT TRUE,
    split_hmac VARCHAR(64) NOT NULL,
    status VARCHAR(32) NOT NULL,
    payload_sha256 VARCHAR(64) NOT NULL,
    version BIGINT NOT NULL DEFAULT 1,
    created_by VARCHAR(128) NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL,
    CONSTRAINT uq_rj_stirling_pdf_burst_f72_tenant_idem UNIQUE (tenant_id, idempotency_key),
    CONSTRAINT chk_rj_stirling_pdf_burst_f72_doc_class CHECK (
        document_class = 'INVOICE'
        OR document_class = 'CHECK_BATCH'
        OR document_class = 'REMITTANCE'
        OR document_class = 'STATEMENT'
    ),
    CONSTRAINT chk_rj_stirling_pdf_burst_f72_trigger CHECK (
        split_trigger = 'BARCODE_QR'
        OR split_trigger = 'REGEX_ANCHOR'
        OR split_trigger = 'FIXED_PAGE_COUNT'
        OR split_trigger = 'MICR_LINE'
    ),
    CONSTRAINT chk_rj_stirling_pdf_burst_f72_max_pages CHECK (
        max_pages_per_burst >= 1 AND max_pages_per_burst <= 500
    ),
    CONSTRAINT chk_rj_stirling_pdf_burst_f72_status CHECK (
        status = 'DRAFT'
        OR status = 'ACTIVE'
        OR status = 'COMPLETED'
        OR status = 'ARCHIVED'
    )
);

CREATE INDEX IF NOT EXISTS idx_rj_stirling_pdf_burst_f72_tenant_status
    ON rj_stirling_pdf_burst_splits_f72 (tenant_id, status, updated_at DESC);

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_burst_split_usage_f72 (
    id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(128) NOT NULL,
    rule_id VARCHAR(64),
    operation VARCHAR(64) NOT NULL,
    actor_id VARCHAR(128) NOT NULL,
    idempotency_key VARCHAR(128),
    max_pages_per_burst INTEGER NOT NULL DEFAULT 1,
    http_status INTEGER NOT NULL,
    event_type VARCHAR(160) NOT NULL,
    correlation_id VARCHAR(128) NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
    CONSTRAINT fk_rj_stirling_pdf_burst_usage_f72_rule
        FOREIGN KEY (rule_id)
        REFERENCES rj_stirling_pdf_burst_splits_f72 (id)
        ON DELETE CASCADE
);

CREATE INDEX IF NOT EXISTS idx_rj_stirling_pdf_burst_usage_f72_tenant_created
    ON rj_stirling_pdf_burst_split_usage_f72 (tenant_id, created_at DESC);
