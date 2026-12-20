-- V43_21: Edge Caching, Streaming & Latency Optimization (R43-F21)
CREATE TABLE IF NOT EXISTS rj_stirling_pdf_perf_benchmark_runs_f21 (
    id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(128) NOT NULL,
    idempotency_key VARCHAR(128) NOT NULL,
    cache_key VARCHAR(128) NOT NULL,
    route_pattern VARCHAR(256) NOT NULL,
    ttl_seconds INTEGER NOT NULL,
    baseline_p95_ms BIGINT NOT NULL,
    observed_p95_ms BIGINT NOT NULL,
    reduction_pct DOUBLE PRECISION NOT NULL,
    etag_sha256 VARCHAR(64) NOT NULL,
    coalesced_hits BIGINT NOT NULL DEFAULT 0,
    status VARCHAR(32) NOT NULL,
    degraded_mode BOOLEAN NOT NULL DEFAULT FALSE,
    payload_sha256 VARCHAR(64) NOT NULL,
    version BIGINT NOT NULL DEFAULT 1,
    created_by VARCHAR(128) NOT NULL,
    created_at TIMESTAMP NOT NULL,
    updated_at TIMESTAMP NOT NULL,
    CONSTRAINT uq_f21_tenant_idem UNIQUE (tenant_id, idempotency_key)
);

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_perf_samples_f21 (
    sample_id VARCHAR(64) PRIMARY KEY,
    benchmark_id VARCHAR(64) NOT NULL,
    tenant_id VARCHAR(128) NOT NULL,
    observed_p95_ms BIGINT NOT NULL,
    cache_hit BOOLEAN NOT NULL,
    recorded_at TIMESTAMP NOT NULL,
    CONSTRAINT fk_f21_sample_bench FOREIGN KEY (benchmark_id)
        REFERENCES rj_stirling_pdf_perf_benchmark_runs_f21 (id) ON DELETE CASCADE
);

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_perf_usage_f21 (
    usage_id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(128) NOT NULL,
    principal_id VARCHAR(128) NOT NULL,
    operation VARCHAR(64) NOT NULL,
    resource_id VARCHAR(64) NOT NULL,
    server_latency_ms BIGINT NOT NULL,
    status_code INTEGER NOT NULL,
    recorded_at TIMESTAMP NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_f21_tenant_cache
    ON rj_stirling_pdf_perf_benchmark_runs_f21 (tenant_id, cache_key);
CREATE INDEX IF NOT EXISTS idx_f21_usage_tenant
    ON rj_stirling_pdf_perf_usage_f21 (tenant_id, recorded_at);
