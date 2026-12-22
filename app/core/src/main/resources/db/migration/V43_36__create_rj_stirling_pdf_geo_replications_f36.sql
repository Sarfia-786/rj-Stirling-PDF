-- R43-F36: Active-Active Multi-Region Geo-Replication
-- PostgreSQL & H2 compatible migration

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_geo_replications_f36 (
    id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(128) NOT NULL,
    idempotency_key VARCHAR(128) NOT NULL,
    topology_name VARCHAR(160) NOT NULL,
    primary_region VARCHAR(64) NOT NULL,
    replica_regions_json TEXT NOT NULL,
    dag_edges_json TEXT NOT NULL,
    conflict_resolution VARCHAR(32) NOT NULL,
    rpo_seconds INTEGER NOT NULL,
    checkpoint_hmac VARCHAR(64) NOT NULL,
    status VARCHAR(32) NOT NULL,
    payload_sha256 VARCHAR(64) NOT NULL,
    version BIGINT NOT NULL DEFAULT 1,
    created_by VARCHAR(128) NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL,
    CONSTRAINT uq_rj_stirling_pdf_georep_f36_tenant_idem UNIQUE (tenant_id, idempotency_key),
    CONSTRAINT chk_rj_stirling_pdf_georep_f36_conflict CHECK (
        conflict_resolution = 'LWW'
        OR conflict_resolution = 'CRDT_MERGE'
        OR conflict_resolution = 'PRIMARY_WINS'
    ),
    CONSTRAINT chk_rj_stirling_pdf_georep_f36_rpo CHECK (
        rpo_seconds >= 1 AND rpo_seconds <= 3600
    ),
    CONSTRAINT chk_rj_stirling_pdf_georep_f36_status CHECK (
        status = 'ACTIVE' OR status = 'PAUSED' OR status = 'DEGRADED'
    )
);

CREATE INDEX IF NOT EXISTS idx_rj_stirling_pdf_georep_f36_tenant_status
    ON rj_stirling_pdf_geo_replications_f36 (tenant_id, status, updated_at DESC);

CREATE INDEX IF NOT EXISTS idx_rj_stirling_pdf_georep_f36_tenant_primary
    ON rj_stirling_pdf_geo_replications_f36 (tenant_id, primary_region);

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_geo_replication_usage_f36 (
    id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(128) NOT NULL,
    replication_id VARCHAR(64),
    operation VARCHAR(64) NOT NULL,
    actor_id VARCHAR(128) NOT NULL,
    idempotency_key VARCHAR(128),
    rpo_seconds INTEGER NOT NULL DEFAULT 0,
    http_status INTEGER NOT NULL,
    event_type VARCHAR(160) NOT NULL,
    correlation_id VARCHAR(128) NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
    CONSTRAINT fk_rj_stirling_pdf_georep_usage_f36_rep
        FOREIGN KEY (replication_id)
        REFERENCES rj_stirling_pdf_geo_replications_f36 (id)
        ON DELETE CASCADE
);

CREATE INDEX IF NOT EXISTS idx_rj_stirling_pdf_georep_usage_f36_tenant_created
    ON rj_stirling_pdf_geo_replication_usage_f36 (tenant_id, created_at DESC);
