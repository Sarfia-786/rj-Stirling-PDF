-- R43-F64: High-Throughput Async gRPC/S3 API (Part of #6)
-- Uses ANSI OR predicates in CHECK constraints for H2 2.4.240 and PostgreSQL compatibility.

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_async_grpc_jobs_f64 (
    id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(128) NOT NULL,
    idempotency_key VARCHAR(128) NOT NULL,
    pipeline_name VARCHAR(255) NOT NULL,
    input_s3_uri VARCHAR(1024) NOT NULL,
    output_s3_uri VARCHAR(1024) NOT NULL,
    worker_concurrency INTEGER NOT NULL,
    priority_class VARCHAR(32) NOT NULL,
    job_hmac VARCHAR(128) NOT NULL,
    status VARCHAR(32) NOT NULL,
    payload_sha256 VARCHAR(64) NOT NULL,
    version INTEGER NOT NULL DEFAULT 1,
    created_by VARCHAR(128) NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT uq_r64_async_grpc_jobs_tenant_idem UNIQUE (tenant_id, idempotency_key),
    CONSTRAINT ck_r64_worker_concurrency CHECK (
        worker_concurrency >= 1 AND worker_concurrency <= 256
    ),
    CONSTRAINT ck_r64_priority_class CHECK (
        priority_class = 'BULK'
        OR priority_class = 'STANDARD'
        OR priority_class = 'REALTIME_HIGH'
    ),
    CONSTRAINT ck_r64_status CHECK (
        status = 'QUEUED'
        OR status = 'DISPATCHED'
        OR status = 'COMPLETED'
        OR status = 'FAILED'
    ),
    CONSTRAINT ck_r64_version CHECK (version >= 1)
);

CREATE INDEX IF NOT EXISTS idx_r64_async_grpc_jobs_tenant_created
    ON rj_stirling_pdf_async_grpc_jobs_f64 (tenant_id, created_at);

CREATE INDEX IF NOT EXISTS idx_r64_async_grpc_jobs_tenant_status
    ON rj_stirling_pdf_async_grpc_jobs_f64 (tenant_id, status);

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_async_grpc_usage_f64 (
    id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(128) NOT NULL,
    job_id VARCHAR(64) NOT NULL,
    operation VARCHAR(64) NOT NULL,
    actor_id VARCHAR(128) NOT NULL,
    idempotency_key VARCHAR(128),
    worker_concurrency INTEGER NOT NULL DEFAULT 1,
    http_status INTEGER NOT NULL,
    event_type VARCHAR(128) NOT NULL,
    correlation_id VARCHAR(128) NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT fk_r64_usage_job FOREIGN KEY (job_id)
        REFERENCES rj_stirling_pdf_async_grpc_jobs_f64 (id)
        ON DELETE CASCADE,
    CONSTRAINT ck_r64_usage_worker_concurrency CHECK (
        worker_concurrency >= 0 AND worker_concurrency <= 256
    ),
    CONSTRAINT ck_r64_usage_http_status CHECK (
        http_status >= 100 AND http_status <= 599
    )
);

CREATE INDEX IF NOT EXISTS idx_r64_usage_tenant_created
    ON rj_stirling_pdf_async_grpc_usage_f64 (tenant_id, created_at);

CREATE INDEX IF NOT EXISTS idx_r64_usage_tenant_job
    ON rj_stirling_pdf_async_grpc_usage_f64 (tenant_id, job_id);
