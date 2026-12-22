-- R43-F59: AES-256 Encryption & Policy Unlocker
-- PostgreSQL & H2 compatible migration

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_aes_policies_f59 (
    id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(128) NOT NULL,
    idempotency_key VARCHAR(128) NOT NULL,
    policy_name VARCHAR(200) NOT NULL,
    cipher_suite VARCHAR(32) NOT NULL,
    allow_print BOOLEAN NOT NULL DEFAULT TRUE,
    allow_copy BOOLEAN NOT NULL DEFAULT FALSE,
    allow_modify BOOLEAN NOT NULL DEFAULT FALSE,
    wrapped_key_envelope TEXT NOT NULL,
    policy_hmac VARCHAR(64) NOT NULL,
    status VARCHAR(32) NOT NULL,
    payload_sha256 VARCHAR(64) NOT NULL,
    version BIGINT NOT NULL DEFAULT 1,
    created_by VARCHAR(128) NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL,
    CONSTRAINT uq_rj_stirling_pdf_aes_f59_tenant_idem UNIQUE (tenant_id, idempotency_key),
    CONSTRAINT chk_rj_stirling_pdf_aes_f59_cipher CHECK (
        cipher_suite = 'AES_256_GCM' OR cipher_suite = 'AES_256_CBC_R6'
    ),
    CONSTRAINT chk_rj_stirling_pdf_aes_f59_status CHECK (
        status = 'LOCKED' OR status = 'UNLOCKED' OR status = 'REVOKED'
    )
);

CREATE INDEX IF NOT EXISTS idx_rj_stirling_pdf_aes_f59_tenant_status
    ON rj_stirling_pdf_aes_policies_f59 (tenant_id, status, updated_at DESC);

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_aes_policy_usage_f59 (
    id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(128) NOT NULL,
    policy_id VARCHAR(64),
    operation VARCHAR(64) NOT NULL,
    actor_id VARCHAR(128) NOT NULL,
    idempotency_key VARCHAR(128),
    cipher_suite VARCHAR(32) NOT NULL,
    http_status INTEGER NOT NULL,
    event_type VARCHAR(160) NOT NULL,
    correlation_id VARCHAR(128) NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
    CONSTRAINT fk_rj_stirling_pdf_aes_usage_f59_policy
        FOREIGN KEY (policy_id)
        REFERENCES rj_stirling_pdf_aes_policies_f59 (id)
        ON DELETE CASCADE
);

CREATE INDEX IF NOT EXISTS idx_rj_stirling_pdf_aes_usage_f59_tenant_created
    ON rj_stirling_pdf_aes_policy_usage_f59 (tenant_id, created_at DESC);
