-- R43-F76: Tauri Desktop Studio (Batch + Hotkey)
-- PostgreSQL & H2 compatible migration

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_tauri_studios_f76 (
    id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(128) NOT NULL,
    idempotency_key VARCHAR(128) NOT NULL,
    profile_name VARCHAR(200) NOT NULL,
    os_target VARCHAR(32) NOT NULL,
    global_hotkey VARCHAR(64) NOT NULL,
    max_batch_files INTEGER NOT NULL,
    offline_only BOOLEAN NOT NULL DEFAULT TRUE,
    studio_hmac VARCHAR(64) NOT NULL,
    status VARCHAR(32) NOT NULL,
    payload_sha256 VARCHAR(64) NOT NULL,
    version BIGINT NOT NULL DEFAULT 1,
    created_by VARCHAR(128) NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL,
    CONSTRAINT uq_rj_stirling_pdf_tds_f76_tenant_idem UNIQUE (tenant_id, idempotency_key),
    CONSTRAINT chk_rj_stirling_pdf_tds_f76_os CHECK (
        os_target = 'LINUX' OR os_target = 'MACOS' OR os_target = 'WINDOWS'
    ),
    CONSTRAINT chk_rj_stirling_pdf_tds_f76_batch CHECK (
        max_batch_files >= 1 AND max_batch_files <= 1000
    ),
    CONSTRAINT chk_rj_stirling_pdf_tds_f76_status CHECK (
        status = 'DRAFT' OR status = 'ACTIVE' OR status = 'PAUSED' OR status = 'ARCHIVED'
    )
);

CREATE INDEX IF NOT EXISTS idx_rj_stirling_pdf_tds_f76_tenant_status
    ON rj_stirling_pdf_tauri_studios_f76 (tenant_id, status, updated_at DESC);

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_tauri_studio_usage_f76 (
    id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(128) NOT NULL,
    profile_id VARCHAR(64),
    operation VARCHAR(64) NOT NULL,
    actor_id VARCHAR(128) NOT NULL,
    idempotency_key VARCHAR(128),
    max_batch_files INTEGER NOT NULL DEFAULT 1,
    http_status INTEGER NOT NULL,
    event_type VARCHAR(160) NOT NULL,
    correlation_id VARCHAR(128) NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
    CONSTRAINT fk_rj_stirling_pdf_tds_usage_f76_prof
        FOREIGN KEY (profile_id)
        REFERENCES rj_stirling_pdf_tauri_studios_f76 (id)
        ON DELETE CASCADE
);

CREATE INDEX IF NOT EXISTS idx_rj_stirling_pdf_tds_usage_f76_tenant_created
    ON rj_stirling_pdf_tauri_studio_usage_f76 (tenant_id, created_at DESC);
