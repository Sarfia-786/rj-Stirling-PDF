-- R43-F44: R34 Neural PII-to-Redaction Bridge (Part of #6)
-- Note: Uses ANSI OR predicates in CHECK constraints for H2 2.4.240 compatibility.

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_pii_redaction_bridges_f44 (
    id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(128) NOT NULL,
    idempotency_key VARCHAR(128) NOT NULL,
    source_ocr_job_id VARCHAR(128) NOT NULL,
    detector_profile VARCHAR(32) NOT NULL,
    confidence_threshold_pct INT NOT NULL,
    entity_types_json TEXT NOT NULL,
    auto_rasterize BOOLEAN NOT NULL DEFAULT TRUE,
    audit_hmac VARCHAR(128) NOT NULL,
    status VARCHAR(32) NOT NULL,
    payload_sha256 VARCHAR(64) NOT NULL,
    version INT NOT NULL DEFAULT 1,
    created_by VARCHAR(128) NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL,
    CONSTRAINT uk_r44_bridge_tenant_idem UNIQUE (tenant_id, idempotency_key),
    CONSTRAINT chk_r44_detector_profile CHECK (
        detector_profile = 'HIPAA_SAFE_HARBOR'
        OR detector_profile = 'GDPR_PII'
        OR detector_profile = 'PCI_DSS'
        OR detector_profile = 'CUSTOM'
    ),
    CONSTRAINT chk_r44_confidence_threshold_pct CHECK (
        confidence_threshold_pct >= 50 AND confidence_threshold_pct <= 100
    ),
    CONSTRAINT chk_r44_status CHECK (
        status = 'ACTIVE'
        OR status = 'PAUSED'
        OR status = 'COMPLETED'
    ),
    CONSTRAINT chk_r44_version CHECK (version >= 1)
);

CREATE INDEX IF NOT EXISTS idx_r44_bridges_tenant_created
    ON rj_stirling_pdf_pii_redaction_bridges_f44 (tenant_id, created_at DESC);

CREATE INDEX IF NOT EXISTS idx_r44_bridges_tenant_ocr_job
    ON rj_stirling_pdf_pii_redaction_bridges_f44 (tenant_id, source_ocr_job_id);

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_pii_redaction_usage_f44 (
    id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(128) NOT NULL,
    bridge_id VARCHAR(64) NOT NULL,
    operation VARCHAR(64) NOT NULL,
    actor_id VARCHAR(128) NOT NULL,
    idempotency_key VARCHAR(128),
    confidence_threshold_pct INT,
    http_status INT NOT NULL,
    event_type VARCHAR(128) NOT NULL,
    correlation_id VARCHAR(128) NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
    CONSTRAINT fk_r44_usage_bridge FOREIGN KEY (bridge_id)
        REFERENCES rj_stirling_pdf_pii_redaction_bridges_f44 (id) ON DELETE CASCADE
);

CREATE INDEX IF NOT EXISTS idx_r44_usage_tenant_bridge_created
    ON rj_stirling_pdf_pii_redaction_usage_f44 (tenant_id, bridge_id, created_at DESC);
