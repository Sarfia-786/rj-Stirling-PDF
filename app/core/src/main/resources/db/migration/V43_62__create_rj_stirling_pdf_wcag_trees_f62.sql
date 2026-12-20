-- R43-F62: Accessibility Tag Tree Editor (WCAG), Part of #6
-- ANSI-compatible DDL verified for H2 2.4.240 and PostgreSQL.

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_wcag_trees_f62 (
    id VARCHAR(64) NOT NULL,
    tenant_id VARCHAR(128) NOT NULL,
    idempotency_key VARCHAR(128) NOT NULL,
    profile_name VARCHAR(255) NOT NULL,
    wcag_level VARCHAR(32) NOT NULL,
    document_lang VARCHAR(16) NOT NULL,
    node_count INT NOT NULL,
    require_alt_text BOOLEAN NOT NULL DEFAULT TRUE,
    audit_hmac VARCHAR(128) NOT NULL,
    status VARCHAR(32) NOT NULL,
    payload_sha256 VARCHAR(64) NOT NULL,
    version INT NOT NULL DEFAULT 1,
    created_by VARCHAR(128) NOT NULL,
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (id),
    CONSTRAINT uq_f62_tenant_idem UNIQUE (tenant_id, idempotency_key),
    CONSTRAINT chk_f62_wcag_level CHECK (
        wcag_level = 'WCAG_21_AA'
        OR wcag_level = 'WCAG_21_AAA'
        OR wcag_level = 'PDF_UA_1'
        OR wcag_level = 'PDF_UA_2'
    ),
    CONSTRAINT chk_f62_node_count CHECK (node_count >= 1 AND node_count <= 50000),
    CONSTRAINT chk_f62_status CHECK (
        status = 'DRAFT'
        OR status = 'VALIDATED'
        OR status = 'NON_COMPLIANT'
        OR status = 'PUBLISHED'
    )
);

CREATE INDEX IF NOT EXISTS idx_f62_trees_tenant_status
    ON rj_stirling_pdf_wcag_trees_f62 (tenant_id, status);

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_wcag_tree_usage_f62 (
    id VARCHAR(64) NOT NULL,
    tenant_id VARCHAR(128) NOT NULL,
    tree_id VARCHAR(64) NOT NULL,
    operation VARCHAR(64) NOT NULL,
    actor_id VARCHAR(128) NOT NULL,
    idempotency_key VARCHAR(128),
    node_count INT NOT NULL,
    http_status INT NOT NULL,
    event_type VARCHAR(64) NOT NULL,
    correlation_id VARCHAR(128) NOT NULL,
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (id),
    CONSTRAINT fk_f62_usage_tree FOREIGN KEY (tree_id)
        REFERENCES rj_stirling_pdf_wcag_trees_f62 (id) ON DELETE CASCADE,
    CONSTRAINT chk_f62_usage_node_count CHECK (node_count >= 0 AND node_count <= 50000)
);

CREATE INDEX IF NOT EXISTS idx_f62_usage_tree_id
    ON rj_stirling_pdf_wcag_tree_usage_f62 (tree_id, created_at);

CREATE INDEX IF NOT EXISTS idx_f62_usage_tenant_id
    ON rj_stirling_pdf_wcag_tree_usage_f62 (tenant_id, created_at);
