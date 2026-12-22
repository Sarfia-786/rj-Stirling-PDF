-- R43-F22: R11 CRDT Multiplayer Co-Editing & Presence (Part of #5)
-- Creates CRDT snapshot store, cascading delta log, and immutable usage ledger.

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_collab_crdt_snapshots_f22 (
    id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(128) NOT NULL,
    idempotency_key VARCHAR(255) NOT NULL,
    document_id VARCHAR(128) NOT NULL,
    room_name VARCHAR(255) NOT NULL,
    state_vector_json TEXT NOT NULL,
    snapshot_sha256 VARCHAR(64) NOT NULL,
    lamport_clock BIGINT NOT NULL DEFAULT 0,
    active_editors_json TEXT NOT NULL,
    status VARCHAR(32) NOT NULL DEFAULT 'ACTIVE',
    degraded_mode BOOLEAN NOT NULL DEFAULT FALSE,
    payload_sha256 VARCHAR(64) NOT NULL,
    version BIGINT NOT NULL DEFAULT 1,
    created_by VARCHAR(128) NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT uq_r22_crdt_snapshots_tenant_idem UNIQUE (tenant_id, idempotency_key)
);

CREATE INDEX IF NOT EXISTS idx_r22_crdt_snapshots_tenant_doc
    ON rj_stirling_pdf_collab_crdt_snapshots_f22 (tenant_id, document_id);

CREATE INDEX IF NOT EXISTS idx_r22_crdt_snapshots_tenant_room
    ON rj_stirling_pdf_collab_crdt_snapshots_f22 (tenant_id, room_name);

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_collab_crdt_deltas_f22 (
    id VARCHAR(64) PRIMARY KEY,
    snapshot_id VARCHAR(64) NOT NULL,
    tenant_id VARCHAR(128) NOT NULL,
    client_id VARCHAR(128) NOT NULL,
    delta_vector_json TEXT NOT NULL,
    lamport_clock BIGINT NOT NULL,
    snapshot_sha256 VARCHAR(64) NOT NULL,
    applied_by VARCHAR(128) NOT NULL,
    applied_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT fk_r22_crdt_deltas_snapshot
        FOREIGN KEY (snapshot_id)
        REFERENCES rj_stirling_pdf_collab_crdt_snapshots_f22 (id)
        ON DELETE CASCADE
);

CREATE INDEX IF NOT EXISTS idx_r22_crdt_deltas_snapshot
    ON rj_stirling_pdf_collab_crdt_deltas_f22 (tenant_id, snapshot_id, applied_at);

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_collab_crdt_usage_f22 (
    id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(128) NOT NULL,
    principal_id VARCHAR(128) NOT NULL,
    snapshot_id VARCHAR(64),
    operation VARCHAR(64) NOT NULL,
    delta_ops_count INT NOT NULL DEFAULT 0,
    active_editor_count INT NOT NULL DEFAULT 0,
    payload_bytes BIGINT NOT NULL DEFAULT 0,
    event_id VARCHAR(64) NOT NULL,
    recorded_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE INDEX IF NOT EXISTS idx_r22_crdt_usage_tenant_time
    ON rj_stirling_pdf_collab_crdt_usage_f22 (tenant_id, recorded_at);
