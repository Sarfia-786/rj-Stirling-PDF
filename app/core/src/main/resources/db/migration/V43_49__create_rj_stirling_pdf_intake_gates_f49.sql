-- R43-F49: R01/R34 Intake & Split-Boundary Gate (Part of #6)
-- ANSI SQL CHECK constraints using OR syntax (avoids H2 2.4.240 ConditionInConstantSet issue).

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_intake_gates_f49 (
    id VARCHAR(64) NOT NULL PRIMARY KEY,
    tenant_id VARCHAR(128) NOT NULL,
    idempotency_key VARCHAR(128) NOT NULL,
    gate_name VARCHAR(255) NOT NULL,
    intake_channel VARCHAR(32) NOT NULL,
    boundary_strategy VARCHAR(32) NOT NULL,
    confidence_threshold_pct INT NOT NULL,
    max_split_documents INT NOT NULL,
    quarantine_on_low_confidence BOOLEAN NOT NULL DEFAULT TRUE,
    gate_policy_hmac VARCHAR(128) NOT NULL,
    status VARCHAR(32) NOT NULL DEFAULT 'ACTIVE',
    payload_sha256 VARCHAR(64) NOT NULL,
    version INT NOT NULL DEFAULT 1,
    created_by VARCHAR(128) NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT uq_r49_intake_gates_tenant_idem UNIQUE (tenant_id, idempotency_key),
    CONSTRAINT chk_r49_intake_channel CHECK (
        intake_channel = 'EMAIL_INGEST'
        OR intake_channel = 'S3_DROP'
        OR intake_channel = 'API_UPLOAD'
        OR intake_channel = 'WATCHED_FOLDER'
    ),
    CONSTRAINT chk_r49_boundary_strategy CHECK (
        boundary_strategy = 'QR_SEPARATOR'
        OR boundary_strategy = 'BLANK_PAGE'
        OR boundary_strategy = 'NEURAL_HEADER'
        OR boundary_strategy = 'FIXED_PAGE_COUNT'
    ),
    CONSTRAINT chk_r49_confidence_pct CHECK (
        confidence_threshold_pct >= 50 AND confidence_threshold_pct <= 100
    ),
    CONSTRAINT chk_r49_max_split_docs CHECK (
        max_split_documents >= 1 AND max_split_documents <= 500
    ),
    CONSTRAINT chk_r49_gate_status CHECK (
        status = 'ACTIVE'
        OR status = 'PAUSED'
        OR status = 'QUARANTINED'
    ),
    CONSTRAINT chk_r49_gate_version CHECK (version >= 1)
);

CREATE INDEX IF NOT EXISTS idx_r49_intake_gates_tenant_status
    ON rj_stirling_pdf_intake_gates_f49 (tenant_id, status);

CREATE INDEX IF NOT EXISTS idx_r49_intake_gates_tenant_updated
    ON rj_stirling_pdf_intake_gates_f49 (tenant_id, updated_at);

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_intake_usage_f49 (
    id VARCHAR(64) NOT NULL PRIMARY KEY,
    tenant_id VARCHAR(128) NOT NULL,
    gate_id VARCHAR(64) NOT NULL,
    operation VARCHAR(64) NOT NULL,
    actor_id VARCHAR(128) NOT NULL,
    idempotency_key VARCHAR(128),
    max_split_documents INT NOT NULL,
    http_status INT NOT NULL,
    event_type VARCHAR(128) NOT NULL,
    correlation_id VARCHAR(128) NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT fk_r49_intake_usage_gate
        FOREIGN KEY (gate_id) REFERENCES rj_stirling_pdf_intake_gates_f49 (id)
        ON DELETE CASCADE,
    CONSTRAINT chk_r49_usage_max_split_docs CHECK (
        max_split_documents >= 0 AND max_split_documents <= 500
    )
);

CREATE INDEX IF NOT EXISTS idx_r49_intake_usage_tenant_gate
    ON rj_stirling_pdf_intake_usage_f49 (tenant_id, gate_id, created_at);
