-- R43-F70: RAM-Only Zero-Disk Ephemeral Mode
-- PostgreSQL & H2 compatible migration

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_ram_sessions_f70 (
    id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(128) NOT NULL,
    idempotency_key VARCHAR(128) NOT NULL,
    policy_name VARCHAR(200) NOT NULL,
    max_heap_mb INTEGER NOT NULL,
    ttl_seconds INTEGER NOT NULL,
    wipe_algorithm VARCHAR(32) NOT NULL,
    forbid_swap_fallback BOOLEAN NOT NULL DEFAULT TRUE,
    attestation_hmac VARCHAR(64) NOT NULL,
    status VARCHAR(32) NOT NULL,
    payload_sha256 VARCHAR(64) NOT NULL,
    version BIGINT NOT NULL DEFAULT 1,
    created_by VARCHAR(128) NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL,
    CONSTRAINT uq_rj_stirling_pdf_ram_f70_tenant_idem UNIQUE (tenant_id, idempotency_key),
    CONSTRAINT chk_rj_stirling_pdf_ram_f70_heap CHECK (
        max_heap_mb >= 16 AND max_heap_mb <= 4096
    ),
    CONSTRAINT chk_rj_stirling_pdf_ram_f70_ttl CHECK (
        ttl_seconds >= 10 AND ttl_seconds <= 3600
    ),
    CONSTRAINT chk_rj_stirling_pdf_ram_f70_wipe CHECK (
        wipe_algorithm = 'ZERO_FILL'
        OR wipe_algorithm = 'RANDOM_OVERWRITE'
        OR wipe_algorithm = 'GCM_KEY_DESTROY'
    ),
    CONSTRAINT chk_rj_stirling_pdf_ram_f70_status CHECK (
        status = 'ACTIVE' OR status = 'WIPED' OR status = 'EXPIRED' OR status = 'REVOKED'
    )
);

CREATE INDEX IF NOT EXISTS idx_rj_stirling_pdf_ram_f70_tenant_status
    ON rj_stirling_pdf_ram_sessions_f70 (tenant_id, status, updated_at DESC);

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_ram_usage_f70 (
    id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(128) NOT NULL,
    policy_id VARCHAR(64),
    operation VARCHAR(64) NOT NULL,
    actor_id VARCHAR(128) NOT NULL,
    idempotency_key VARCHAR(128),
    max_heap_mb INTEGER NOT NULL DEFAULT 256,
    http_status INTEGER NOT NULL,
    event_type VARCHAR(160) NOT NULL,
    correlation_id VARCHAR(128) NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
    CONSTRAINT fk_rj_stirling_pdf_ram_usage_f70_pol
        FOREIGN KEY (policy_id)
        REFERENCES rj_stirling_pdf_ram_sessions_f70 (id)
        ON DELETE CASCADE
);

CREATE INDEX IF NOT EXISTS idx_rj_stirling_pdf_ram_usage_f70_tenant_created
    ON rj_stirling_pdf_ram_usage_f70 (tenant_id, created_at DESC);
