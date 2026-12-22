-- R43-F75: R08 E2EE Encrypted Batch Archive
-- PostgreSQL & H2 compatible migration

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_e2ee_archives_f75 (
    id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(128) NOT NULL,
    idempotency_key VARCHAR(128) NOT NULL,
    archive_name VARCHAR(200) NOT NULL,
    cipher_suite VARCHAR(32) NOT NULL,
    kdf_algorithm VARCHAR(32) NOT NULL,
    item_count INTEGER NOT NULL,
    retention_days INTEGER NOT NULL,
    archive_hmac VARCHAR(64) NOT NULL,
    status VARCHAR(32) NOT NULL,
    payload_sha256 VARCHAR(64) NOT NULL,
    version BIGINT NOT NULL DEFAULT 1,
    created_by VARCHAR(128) NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL,
    CONSTRAINT uq_rj_stirling_pdf_e2ee_f75_tenant_idem UNIQUE (tenant_id, idempotency_key),
    CONSTRAINT chk_rj_stirling_pdf_e2ee_f75_cipher CHECK (
        cipher_suite = 'AES_256_GCM' OR cipher_suite = 'CHACHA20_POLY1305'
    ),
    CONSTRAINT chk_rj_stirling_pdf_e2ee_f75_kdf CHECK (
        kdf_algorithm = 'PBKDF2_SHA256' OR kdf_algorithm = 'HKDF_SHA256'
    ),
    CONSTRAINT chk_rj_stirling_pdf_e2ee_f75_items CHECK (
        item_count >= 1 AND item_count <= 10000
    ),
    CONSTRAINT chk_rj_stirling_pdf_e2ee_f75_ret CHECK (
        retention_days >= 1 AND retention_days <= 3650
    ),
    CONSTRAINT chk_rj_stirling_pdf_e2ee_f75_status CHECK (
        status = 'STAGING' OR status = 'SEALED' OR status = 'EXPIRED' OR status = 'SHREDDED'
    )
);

CREATE INDEX IF NOT EXISTS idx_rj_stirling_pdf_e2ee_f75_tenant_status
    ON rj_stirling_pdf_e2ee_archives_f75 (tenant_id, status, updated_at DESC);

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_e2ee_usage_f75 (
    id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(128) NOT NULL,
    archive_id VARCHAR(64),
    operation VARCHAR(64) NOT NULL,
    actor_id VARCHAR(128) NOT NULL,
    idempotency_key VARCHAR(128),
    item_count INTEGER NOT NULL DEFAULT 1,
    http_status INTEGER NOT NULL,
    event_type VARCHAR(160) NOT NULL,
    correlation_id VARCHAR(128) NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
    CONSTRAINT fk_rj_stirling_pdf_e2ee_usage_f75_arc
        FOREIGN KEY (archive_id)
        REFERENCES rj_stirling_pdf_e2ee_archives_f75 (id)
        ON DELETE CASCADE
);

CREATE INDEX IF NOT EXISTS idx_rj_stirling_pdf_e2ee_usage_f75_tenant_created
    ON rj_stirling_pdf_e2ee_usage_f75 (tenant_id, created_at DESC);
