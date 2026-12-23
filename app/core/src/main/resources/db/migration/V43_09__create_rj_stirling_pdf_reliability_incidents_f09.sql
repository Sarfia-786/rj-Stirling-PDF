CREATE TABLE IF NOT EXISTS rj_stirling_pdf_reliability_incidents_f09 (
    id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(128) NOT NULL,
    idempotency_key VARCHAR(128) NOT NULL,
    payload_sha256 VARCHAR(64) NOT NULL,
    state VARCHAR(32) NOT NULL,
    version BIGINT NOT NULL,
    object_type VARCHAR(128) NOT NULL,
    object_id VARCHAR(256) NOT NULL,
    relation VARCHAR(64) NOT NULL,
    subject_id VARCHAR(256) NOT NULL,
    allowed BOOLEAN NOT NULL,
    zed_token VARCHAR(512) NOT NULL,
    tokens_remaining INT NOT NULL,
    audit_checksum VARCHAR(64) NOT NULL,
    degraded_fallback_used BOOLEAN NOT NULL,
    latency_ms BIGINT NOT NULL,
    created_at TIMESTAMP NOT NULL,
    updated_at TIMESTAMP NOT NULL,
    CONSTRAINT uq_rj_f09_tenant_idempotency UNIQUE (tenant_id, idempotency_key)
);

CREATE INDEX IF NOT EXISTS idx_rj_f09_incidents_tenant_created
    ON rj_stirling_pdf_reliability_incidents_f09 (tenant_id, created_at);

CREATE INDEX IF NOT EXISTS idx_rj_f09_incidents_tenant_state
    ON rj_stirling_pdf_reliability_incidents_f09 (tenant_id, state);

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_reliability_audit_f09 (
    audit_id VARCHAR(64) PRIMARY KEY,
    incident_id VARCHAR(64) NOT NULL,
    tenant_id VARCHAR(128) NOT NULL,
    from_state VARCHAR(32),
    to_state VARCHAR(32) NOT NULL,
    actor_id VARCHAR(256) NOT NULL,
    event_type VARCHAR(128) NOT NULL,
    reason VARCHAR(512),
    previous_checksum VARCHAR(64) NOT NULL,
    entry_checksum VARCHAR(64) NOT NULL,
    occurred_at TIMESTAMP NOT NULL,
    CONSTRAINT fk_rj_f09_audit_incident
        FOREIGN KEY (incident_id)
        REFERENCES rj_stirling_pdf_reliability_incidents_f09 (id)
        ON DELETE CASCADE
);

CREATE INDEX IF NOT EXISTS idx_rj_f09_audit_incident_occurred
    ON rj_stirling_pdf_reliability_audit_f09 (incident_id, occurred_at);

CREATE INDEX IF NOT EXISTS idx_rj_f09_audit_tenant_occurred
    ON rj_stirling_pdf_reliability_audit_f09 (tenant_id, occurred_at);
