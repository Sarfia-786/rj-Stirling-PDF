-- R43-F14: R24 Hybrid Lexical-Vector Search Adapter schema
-- Tables: sync checkpoints (indexed documents + 8-bit quantized vectors),
-- cascading lexical term index, and immutable usage ledger.

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_search_sync_checkpoints_f14 (
    id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(128) NOT NULL,
    idempotency_key VARCHAR(255) NOT NULL,
    document_id VARCHAR(255) NOT NULL,
    title VARCHAR(512) NOT NULL,
    content_text TEXT NOT NULL,
    content_sha256 CHAR(64) NOT NULL,
    quantized_vector_b64 TEXT NOT NULL,
    vector_min DOUBLE PRECISION NOT NULL,
    vector_max DOUBLE PRECISION NOT NULL,
    vector_dims INT NOT NULL,
    tags_json TEXT NOT NULL,
    version BIGINT NOT NULL DEFAULT 1,
    checkpoint_seq BIGINT NOT NULL,
    created_by VARCHAR(128) NOT NULL,
    created_at TIMESTAMP NOT NULL,
    updated_at TIMESTAMP NOT NULL,
    CONSTRAINT uq_r24_search_tenant_idem_f14 UNIQUE (tenant_id, idempotency_key)
);

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_search_terms_f14 (
    id VARCHAR(64) PRIMARY KEY,
    checkpoint_id VARCHAR(64) NOT NULL,
    tenant_id VARCHAR(128) NOT NULL,
    term VARCHAR(128) NOT NULL,
    term_frequency INT NOT NULL,
    doc_length INT NOT NULL,
    CONSTRAINT fk_r24_search_terms_checkpoint_f14
        FOREIGN KEY (checkpoint_id)
        REFERENCES rj_stirling_pdf_search_sync_checkpoints_f14 (id)
        ON DELETE CASCADE
);

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_search_usage_f14 (
    id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(128) NOT NULL,
    principal_id VARCHAR(128) NOT NULL,
    operation VARCHAR(64) NOT NULL,
    document_id VARCHAR(255),
    checkpoint_id VARCHAR(64),
    result_count INT NOT NULL DEFAULT 0,
    degraded_fallback BOOLEAN NOT NULL DEFAULT FALSE,
    latency_ms BIGINT NOT NULL,
    request_sha256 CHAR(64) NOT NULL,
    correlation_id VARCHAR(128) NOT NULL,
    recorded_at TIMESTAMP NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_r24_search_ckpt_tenant_seq_f14
    ON rj_stirling_pdf_search_sync_checkpoints_f14 (tenant_id, checkpoint_seq);

CREATE INDEX IF NOT EXISTS idx_r24_search_ckpt_tenant_doc_f14
    ON rj_stirling_pdf_search_sync_checkpoints_f14 (tenant_id, document_id);

CREATE INDEX IF NOT EXISTS idx_r24_search_terms_tenant_term_f14
    ON rj_stirling_pdf_search_terms_f14 (tenant_id, term);

CREATE INDEX IF NOT EXISTS idx_r24_search_terms_ckpt_f14
    ON rj_stirling_pdf_search_terms_f14 (checkpoint_id);

CREATE INDEX IF NOT EXISTS idx_r24_search_usage_tenant_time_f14
    ON rj_stirling_pdf_search_usage_f14 (tenant_id, recorded_at);
