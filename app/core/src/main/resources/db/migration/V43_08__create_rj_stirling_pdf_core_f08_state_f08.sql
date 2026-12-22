CREATE TABLE IF NOT EXISTS rj_stirling_pdf_core_f08_state_f08 (
    id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(128) NOT NULL,
    idempotency_key VARCHAR(128) NOT NULL,
    payload_sha256 VARCHAR(64) NOT NULL,
    state VARCHAR(32) NOT NULL,
    version BIGINT NOT NULL,
    realm_name VARCHAR(128) NOT NULL,
    abi_version VARCHAR(16) NOT NULL,
    policy_digest VARCHAR(64) NOT NULL,
    audit_checksum VARCHAR(64) NOT NULL,
    degraded_fallback_used BOOLEAN NOT NULL DEFAULT FALSE,
    latency_ms BIGINT NOT NULL DEFAULT 0,
    manifest_json TEXT,
    created_at TIMESTAMP NOT NULL,
    updated_at TIMESTAMP NOT NULL,
    CONSTRAINT uq_rj_stirling_pdf_core_f08_tenant_idem UNIQUE (tenant_id, idempotency_key)
);

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_core_f08_audit_f08 (
    id VARCHAR(64) PRIMARY KEY,
    policy_id VARCHAR(64) NOT NULL,
    tenant_id VARCHAR(128) NOT NULL,
    sequence_num INT NOT NULL,
    from_state VARCHAR(32) NOT NULL,
    to_state VARCHAR(32) NOT NULL,
    actor_id VARCHAR(128) NOT NULL,
    event_type VARCHAR(128) NOT NULL,
    reason VARCHAR(512),
    prev_checksum VARCHAR(64) NOT NULL,
    checksum VARCHAR(64) NOT NULL,
    occurred_at TIMESTAMP NOT NULL,
    CONSTRAINT fk_rj_stirling_pdf_core_f08_audit_policy
        FOREIGN KEY (policy_id)
        REFERENCES rj_stirling_pdf_core_f08_state_f08 (id)
        ON DELETE CASCADE
);

CREATE INDEX IF NOT EXISTS idx_rj_f08_state_tenant
    ON rj_stirling_pdf_core_f08_state_f08 (tenant_id, state);

CREATE INDEX IF NOT EXISTS idx_rj_f08_audit_policy_seq
    ON rj_stirling_pdf_core_f08_audit_f08 (policy_id, sequence_num);
