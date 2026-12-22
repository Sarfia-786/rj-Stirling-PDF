-- R43-F52: Watched-Folder & S3/R2 Batch Daemon (Part of #6)
-- Uses ANSI OR predicates in CHECK constraints for H2 2.4.240 and PostgreSQL compatibility.

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_watch_daemons_f52 (
    id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(128) NOT NULL,
    idempotency_key VARCHAR(128) NOT NULL,
    daemon_name VARCHAR(255) NOT NULL,
    source_type VARCHAR(32) NOT NULL,
    source_uri VARCHAR(1024) NOT NULL,
    poll_interval_sec INTEGER NOT NULL,
    max_batch_size INTEGER NOT NULL,
    delete_on_success BOOLEAN NOT NULL DEFAULT FALSE,
    daemon_hmac VARCHAR(128) NOT NULL,
    status VARCHAR(32) NOT NULL,
    payload_sha256 VARCHAR(64) NOT NULL,
    version INTEGER NOT NULL DEFAULT 1,
    created_by VARCHAR(128) NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT uq_r52_daemons_tenant_idem UNIQUE (tenant_id, idempotency_key),
    CONSTRAINT ck_r52_source_type CHECK (
        source_type = 'LOCAL_FOLDER'
        OR source_type = 'S3_BUCKET'
        OR source_type = 'CLOUDFLARE_R2'
        OR source_type = 'GCS_BUCKET'
    ),
    CONSTRAINT ck_r52_poll_interval_sec CHECK (
        poll_interval_sec >= 5 AND poll_interval_sec <= 3600
    ),
    CONSTRAINT ck_r52_max_batch_size CHECK (
        max_batch_size >= 1 AND max_batch_size <= 1000
    ),
    CONSTRAINT ck_r52_status CHECK (
        status = 'ACTIVE'
        OR status = 'PAUSED'
        OR status = 'DRAINING'
    ),
    CONSTRAINT ck_r52_version CHECK (version >= 1)
);

CREATE INDEX IF NOT EXISTS idx_r52_daemons_tenant_created
    ON rj_stirling_pdf_watch_daemons_f52 (tenant_id, created_at);

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_watch_daemon_usage_f52 (
    id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(128) NOT NULL,
    daemon_id VARCHAR(64) NOT NULL,
    operation VARCHAR(64) NOT NULL,
    actor_id VARCHAR(128) NOT NULL,
    idempotency_key VARCHAR(128),
    max_batch_size INTEGER NOT NULL DEFAULT 0,
    http_status INTEGER NOT NULL,
    event_type VARCHAR(128) NOT NULL,
    correlation_id VARCHAR(128) NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT fk_r52_usage_daemon FOREIGN KEY (daemon_id)
        REFERENCES rj_stirling_pdf_watch_daemons_f52 (id)
        ON DELETE CASCADE,
    CONSTRAINT ck_r52_usage_max_batch_size CHECK (max_batch_size >= 0),
    CONSTRAINT ck_r52_usage_http_status CHECK (http_status >= 100 AND http_status <= 599)
);

CREATE INDEX IF NOT EXISTS idx_r52_usage_tenant_created
    ON rj_stirling_pdf_watch_daemon_usage_f52 (tenant_id, created_at);

CREATE INDEX IF NOT EXISTS idx_r52_usage_tenant_daemon
    ON rj_stirling_pdf_watch_daemon_usage_f52 (tenant_id, daemon_id);
