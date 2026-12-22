-- R43-F68: Font Subset, Embed & Outline Flattener schema (H2 2.4.240 & PostgreSQL compatible)

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_font_flatteners_f68 (
    id VARCHAR(64) NOT NULL PRIMARY KEY,
    tenant_id VARCHAR(128) NOT NULL,
    idempotency_key VARCHAR(128) NOT NULL,
    profile_name VARCHAR(255) NOT NULL,
    flatten_strategy VARCHAR(32) NOT NULL,
    subset_threshold_pct INTEGER NOT NULL,
    preserve_cjk_cid BOOLEAN NOT NULL DEFAULT TRUE,
    strip_unused_glyphs BOOLEAN NOT NULL DEFAULT TRUE,
    font_hmac VARCHAR(128) NOT NULL,
    status VARCHAR(32) NOT NULL,
    payload_sha256 VARCHAR(64) NOT NULL,
    version BIGINT NOT NULL DEFAULT 1,
    created_by VARCHAR(128) NOT NULL,
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT uq_r68_font_flat_tenant_idem UNIQUE (tenant_id, idempotency_key),
    CONSTRAINT chk_r68_font_flat_strategy CHECK (
        flatten_strategy = 'SUBSET_EMBED'
        OR flatten_strategy = 'FULL_EMBED'
        OR flatten_strategy = 'OUTLINE_CURVES'
    ),
    CONSTRAINT chk_r68_font_flat_subset_pct CHECK (
        subset_threshold_pct >= 1 AND subset_threshold_pct <= 100
    ),
    CONSTRAINT chk_r68_font_flat_status CHECK (
        status = 'DRAFT'
        OR status = 'PROCESSED'
        OR status = 'VERIFIED'
        OR status = 'ARCHIVED'
    ),
    CONSTRAINT chk_r68_font_flat_version CHECK (version >= 1)
);

CREATE INDEX IF NOT EXISTS idx_r68_font_flat_tenant_status
    ON rj_stirling_pdf_font_flatteners_f68 (tenant_id, status, updated_at DESC);

CREATE INDEX IF NOT EXISTS idx_r68_font_flat_tenant_strategy
    ON rj_stirling_pdf_font_flatteners_f68 (tenant_id, flatten_strategy);

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_font_flattener_usage_f68 (
    id VARCHAR(64) NOT NULL PRIMARY KEY,
    tenant_id VARCHAR(128) NOT NULL,
    profile_id VARCHAR(64) NOT NULL,
    operation VARCHAR(64) NOT NULL,
    actor_id VARCHAR(128) NOT NULL,
    idempotency_key VARCHAR(128),
    subset_threshold_pct INTEGER,
    http_status INTEGER NOT NULL,
    event_type VARCHAR(64) NOT NULL,
    correlation_id VARCHAR(128) NOT NULL,
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT fk_r68_font_flat_usage_profile
        FOREIGN KEY (profile_id)
        REFERENCES rj_stirling_pdf_font_flatteners_f68 (id)
        ON DELETE CASCADE,
    CONSTRAINT chk_r68_font_flat_usage_pct CHECK (
        subset_threshold_pct IS NULL
        OR (subset_threshold_pct >= 1 AND subset_threshold_pct <= 100)
    )
);

CREATE INDEX IF NOT EXISTS idx_r68_font_flat_usage_tenant_profile
    ON rj_stirling_pdf_font_flattener_usage_f68 (tenant_id, profile_id, created_at DESC);
