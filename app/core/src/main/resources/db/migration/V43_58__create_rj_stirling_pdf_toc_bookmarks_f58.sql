-- R43-F58: Header/Footer, TOC & Auto-Bookmark (Part of #6)
-- Uses ANSI OR predicates in CHECK constraints for H2 2.4.240 and PostgreSQL compatibility.

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_toc_bookmarks_f58 (
    id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(128) NOT NULL,
    idempotency_key VARCHAR(128) NOT NULL,
    template_name VARCHAR(255) NOT NULL,
    header_pattern VARCHAR(512) NOT NULL,
    footer_pattern VARCHAR(512) NOT NULL,
    toc_depth INTEGER NOT NULL,
    auto_detect_headings BOOLEAN NOT NULL DEFAULT TRUE,
    bookmark_hmac VARCHAR(128) NOT NULL,
    status VARCHAR(32) NOT NULL,
    payload_sha256 VARCHAR(64) NOT NULL,
    version INTEGER NOT NULL DEFAULT 1,
    created_by VARCHAR(128) NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT uq_r58_bookmarks_tenant_idem UNIQUE (tenant_id, idempotency_key),
    CONSTRAINT ck_r58_toc_depth CHECK (toc_depth >= 1 AND toc_depth <= 6),
    CONSTRAINT ck_r58_status CHECK (
        status = 'DRAFT'
        OR status = 'ACTIVE'
        OR status = 'ARCHIVED'
    ),
    CONSTRAINT ck_r58_version CHECK (version >= 1)
);

CREATE INDEX IF NOT EXISTS idx_r58_bookmarks_tenant_created
    ON rj_stirling_pdf_toc_bookmarks_f58 (tenant_id, created_at);

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_toc_bookmark_usage_f58 (
    id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(128) NOT NULL,
    bookmark_id VARCHAR(64) NOT NULL,
    operation VARCHAR(64) NOT NULL,
    actor_id VARCHAR(128) NOT NULL,
    idempotency_key VARCHAR(128),
    toc_depth INTEGER NOT NULL DEFAULT 1,
    http_status INTEGER NOT NULL,
    event_type VARCHAR(128) NOT NULL,
    correlation_id VARCHAR(128) NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT fk_r58_usage_bookmark FOREIGN KEY (bookmark_id)
        REFERENCES rj_stirling_pdf_toc_bookmarks_f58 (id)
        ON DELETE CASCADE,
    CONSTRAINT ck_r58_usage_toc_depth CHECK (toc_depth >= 1 AND toc_depth <= 6),
    CONSTRAINT ck_r58_usage_http_status CHECK (http_status >= 100 AND http_status <= 599)
);

CREATE INDEX IF NOT EXISTS idx_r58_usage_tenant_created
    ON rj_stirling_pdf_toc_bookmark_usage_f58 (tenant_id, created_at);

CREATE INDEX IF NOT EXISTS idx_r58_usage_tenant_bookmark
    ON rj_stirling_pdf_toc_bookmark_usage_f58 (tenant_id, bookmark_id);
