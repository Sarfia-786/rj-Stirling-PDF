-- R43-F74: Chrome/Edge Extension Quick-PDF Dock (Part of #6)
-- PostgreSQL & H2 compatible migration

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_ext_docks_f74 (
    id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(128) NOT NULL,
    idempotency_key VARCHAR(128) NOT NULL,
    dock_name VARCHAR(200) NOT NULL,
    browser_target VARCHAR(32) NOT NULL,
    default_action VARCHAR(32) NOT NULL,
    max_tab_batch INTEGER NOT NULL,
    require_domain_allowlist BOOLEAN NOT NULL DEFAULT TRUE,
    dock_hmac VARCHAR(64) NOT NULL,
    status VARCHAR(32) NOT NULL,
    payload_sha256 VARCHAR(64) NOT NULL,
    version BIGINT NOT NULL DEFAULT 1,
    created_by VARCHAR(128) NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL,
    CONSTRAINT uq_rj_stirling_pdf_ext_f74_tenant_idem UNIQUE (tenant_id, idempotency_key),
    CONSTRAINT chk_rj_stirling_pdf_ext_f74_browser CHECK (
        browser_target = 'CHROME_MV3'
        OR browser_target = 'EDGE_MV3'
        OR browser_target = 'ENTERPRISE_GPO'
    ),
    CONSTRAINT chk_rj_stirling_pdf_ext_f74_action CHECK (
        default_action = 'PRINT_TO_PDF'
        OR default_action = 'MERGE_TABS'
        OR default_action = 'REDACT_CLIP'
        OR default_action = 'OCR_CAPTURE'
    ),
    CONSTRAINT chk_rj_stirling_pdf_ext_f74_batch CHECK (
        max_tab_batch >= 1 AND max_tab_batch <= 50
    ),
    CONSTRAINT chk_rj_stirling_pdf_ext_f74_status CHECK (
        status = 'DRAFT'
        OR status = 'ACTIVE'
        OR status = 'REVOKED'
        OR status = 'ARCHIVED'
    )
);

CREATE INDEX IF NOT EXISTS idx_rj_stirling_pdf_ext_f74_tenant_status
    ON rj_stirling_pdf_ext_docks_f74 (tenant_id, status, updated_at DESC);

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_ext_dock_usage_f74 (
    id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(128) NOT NULL,
    dock_id VARCHAR(64),
    operation VARCHAR(64) NOT NULL,
    actor_id VARCHAR(128) NOT NULL,
    idempotency_key VARCHAR(128),
    max_tab_batch INTEGER NOT NULL DEFAULT 10,
    http_status INTEGER NOT NULL,
    event_type VARCHAR(160) NOT NULL,
    correlation_id VARCHAR(128) NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
    CONSTRAINT fk_rj_stirling_pdf_ext_usage_f74_dock
        FOREIGN KEY (dock_id)
        REFERENCES rj_stirling_pdf_ext_docks_f74 (id)
        ON DELETE CASCADE
);

CREATE INDEX IF NOT EXISTS idx_rj_stirling_pdf_ext_usage_f74_tenant_created
    ON rj_stirling_pdf_ext_dock_usage_f74 (tenant_id, created_at DESC);
