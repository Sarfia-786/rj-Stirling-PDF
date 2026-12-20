-- V43_11: R07 Telemetry, Error & Usage Metering Hook (R43-F11)
CREATE TABLE IF NOT EXISTS rj_stirling_pdf_telemetry_slo_windows_f11 (
    id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(128) NOT NULL,
    idempotency_key VARCHAR(128) NOT NULL,
    service_name VARCHAR(128) NOT NULL,
    window_minutes INTEGER NOT NULL,
    error_rate_budget DOUBLE PRECISION NOT NULL,
    p95_latency_budget_ms DOUBLE PRECISION NOT NULL,
    base_sample_rate DOUBLE PRECISION NOT NULL,
    effective_sample_rate DOUBLE PRECISION NOT NULL,
    observed_latency_ms DOUBLE PRECISION NOT NULL,
    error_count BIGINT NOT NULL,
    request_count BIGINT NOT NULL,
    trace_retained BOOLEAN NOT NULL,
    retention_reason VARCHAR(64) NOT NULL,
    slo_breached BOOLEAN NOT NULL,
    degraded_mode BOOLEAN NOT NULL DEFAULT FALSE,
    payload_sha256 VARCHAR(64) NOT NULL,
    version BIGINT NOT NULL DEFAULT 1,
    created_by VARCHAR(128) NOT NULL,
    created_at TIMESTAMP NOT NULL,
    updated_at TIMESTAMP NOT NULL,
    CONSTRAINT uq_f11_tenant_idem UNIQUE (tenant_id, idempotency_key)
);

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_telemetry_samples_f11 (
    sample_id VARCHAR(64) PRIMARY KEY,
    window_id VARCHAR(64) NOT NULL,
    tenant_id VARCHAR(128) NOT NULL,
    trace_id VARCHAR(64) NOT NULL,
    latency_ms DOUBLE PRECISION NOT NULL,
    is_error BOOLEAN NOT NULL,
    cost_anomaly BOOLEAN NOT NULL,
    retained BOOLEAN NOT NULL,
    recorded_at TIMESTAMP NOT NULL,
    CONSTRAINT fk_f11_sample_window FOREIGN KEY (window_id)
        REFERENCES rj_stirling_pdf_telemetry_slo_windows_f11 (id) ON DELETE CASCADE
);

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_telemetry_usage_f11 (
    usage_id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(128) NOT NULL,
    principal_id VARCHAR(128) NOT NULL,
    operation VARCHAR(64) NOT NULL,
    resource_id VARCHAR(64) NOT NULL,
    server_latency_ms BIGINT NOT NULL,
    status_code INTEGER NOT NULL,
    recorded_at TIMESTAMP NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_f11_tenant_service
    ON rj_stirling_pdf_telemetry_slo_windows_f11 (tenant_id, service_name);
CREATE INDEX IF NOT EXISTS idx_f11_usage_tenant
    ON rj_stirling_pdf_telemetry_usage_f11 (tenant_id, recorded_at);
