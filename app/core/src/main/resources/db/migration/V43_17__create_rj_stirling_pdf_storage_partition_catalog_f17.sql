-- R43-F17: Postgres / Object-Store Partitioning & Backup Catalog
-- Flyway migration V43_17 (PostgreSQL & H2 compatible)

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_storage_partition_catalog_f17 (
    id                      VARCHAR(128) PRIMARY KEY,
    tenant_id               VARCHAR(128) NOT NULL,
    idempotency_key         VARCHAR(255) NOT NULL,
    logical_table           VARCHAR(128) NOT NULL,
    shard_count             INTEGER      NOT NULL CHECK (shard_count >= 1 AND shard_count <= 1024),
    partition_bucket        INTEGER      NOT NULL CHECK (partition_bucket >= 0),
    time_range_key          VARCHAR(16)  NOT NULL,
    storage_tier            VARCHAR(32)  NOT NULL,
    backup_checksum_sha256  VARCHAR(64)  NOT NULL,
    retention_days          INTEGER      NOT NULL CHECK (retention_days >= 1),
    backup_status           VARCHAR(32)  NOT NULL,
    degraded_mode           BOOLEAN      NOT NULL DEFAULT FALSE,
    payload_sha256          VARCHAR(64)  NOT NULL,
    version                 BIGINT       NOT NULL DEFAULT 1,
    created_by              VARCHAR(128) NOT NULL,
    created_at              TIMESTAMP WITH TIME ZONE NOT NULL,
    updated_at              TIMESTAMP WITH TIME ZONE NOT NULL,
    CONSTRAINT uq_r17_storage_partition_tenant_idem UNIQUE (tenant_id, idempotency_key)
);

CREATE INDEX IF NOT EXISTS idx_r17_storage_partition_tenant
    ON rj_stirling_pdf_storage_partition_catalog_f17 (tenant_id);

CREATE INDEX IF NOT EXISTS idx_r17_storage_partition_route
    ON rj_stirling_pdf_storage_partition_catalog_f17 (tenant_id, logical_table, time_range_key);

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_storage_backups_f17 (
    id                      VARCHAR(128) PRIMARY KEY,
    partition_id            VARCHAR(128) NOT NULL,
    tenant_id               VARCHAR(128) NOT NULL,
    snapshot_uri            VARCHAR(512) NOT NULL,
    backup_checksum_sha256  VARCHAR(64)  NOT NULL,
    verified                BOOLEAN      NOT NULL DEFAULT FALSE,
    backup_status           VARCHAR(32)  NOT NULL,
    bytes_written           BIGINT       NOT NULL DEFAULT 0,
    recorded_by             VARCHAR(128) NOT NULL,
    recorded_at             TIMESTAMP WITH TIME ZONE NOT NULL,
    CONSTRAINT fk_r17_storage_backups_partition
        FOREIGN KEY (partition_id)
        REFERENCES rj_stirling_pdf_storage_partition_catalog_f17 (id)
        ON DELETE CASCADE
);

CREATE INDEX IF NOT EXISTS idx_r17_storage_backups_partition
    ON rj_stirling_pdf_storage_backups_f17 (partition_id);

CREATE INDEX IF NOT EXISTS idx_r17_storage_backups_tenant
    ON rj_stirling_pdf_storage_backups_f17 (tenant_id, recorded_at);

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_storage_usage_f17 (
    id                      VARCHAR(128) PRIMARY KEY,
    tenant_id               VARCHAR(128) NOT NULL,
    partition_id            VARCHAR(128),
    operation               VARCHAR(64)  NOT NULL,
    principal_id            VARCHAR(128) NOT NULL,
    latency_ms              BIGINT       NOT NULL,
    status_code             INTEGER      NOT NULL,
    degraded_mode           BOOLEAN      NOT NULL DEFAULT FALSE,
    correlation_id          VARCHAR(128) NOT NULL,
    event_id                VARCHAR(128) NOT NULL,
    recorded_at             TIMESTAMP WITH TIME ZONE NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_r17_storage_usage_tenant_time
    ON rj_stirling_pdf_storage_usage_f17 (tenant_id, recorded_at);
