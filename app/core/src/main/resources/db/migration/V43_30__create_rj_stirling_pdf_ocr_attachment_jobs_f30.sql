-- Feature R43-F30: R34 Neural OCR & R43 Attachment Ingestion
-- 4-layer production schema: jobs, cascading OCR text chunks, and immutable usage ledger.

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_ocr_attachment_jobs_f30 (
    id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(128) NOT NULL,
    idempotency_key VARCHAR(128) NOT NULL,
    filename VARCHAR(255) NOT NULL,
    mime_type VARCHAR(128) NOT NULL,
    size_bytes BIGINT NOT NULL,
    language_code VARCHAR(32) NOT NULL DEFAULT 'eng',
    extracted_text TEXT NOT NULL,
    confidence_score DOUBLE PRECISION NOT NULL DEFAULT 0.0,
    attachment_sha256 VARCHAR(64) NOT NULL,
    quarantined BOOLEAN NOT NULL DEFAULT FALSE,
    status VARCHAR(32) NOT NULL,
    payload_sha256 VARCHAR(64) NOT NULL,
    version BIGINT NOT NULL DEFAULT 1,
    created_by VARCHAR(128) NOT NULL,
    created_at TIMESTAMP NOT NULL,
    updated_at TIMESTAMP NOT NULL,
    CONSTRAINT uq_rj_ocr_jobs_f30_tenant_idem UNIQUE (tenant_id, idempotency_key)
);

CREATE INDEX IF NOT EXISTS idx_rj_ocr_jobs_f30_tenant_created
    ON rj_stirling_pdf_ocr_attachment_jobs_f30 (tenant_id, created_at DESC);

CREATE INDEX IF NOT EXISTS idx_rj_ocr_jobs_f30_tenant_status
    ON rj_stirling_pdf_ocr_attachment_jobs_f30 (tenant_id, status);

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_ocr_attachment_chunks_f30 (
    id VARCHAR(64) PRIMARY KEY,
    job_id VARCHAR(64) NOT NULL,
    tenant_id VARCHAR(128) NOT NULL,
    chunk_index INTEGER NOT NULL,
    content TEXT NOT NULL,
    token_estimate INTEGER NOT NULL,
    char_offset_start INTEGER NOT NULL,
    char_offset_end INTEGER NOT NULL,
    created_at TIMESTAMP NOT NULL,
    CONSTRAINT fk_rj_ocr_chunks_f30_job
        FOREIGN KEY (job_id)
        REFERENCES rj_stirling_pdf_ocr_attachment_jobs_f30 (id)
        ON DELETE CASCADE,
    CONSTRAINT uq_rj_ocr_chunks_f30_job_idx UNIQUE (job_id, chunk_index)
);

CREATE INDEX IF NOT EXISTS idx_rj_ocr_chunks_f30_tenant_job
    ON rj_stirling_pdf_ocr_attachment_chunks_f30 (tenant_id, job_id, chunk_index);

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_ocr_attachment_usage_f30 (
    id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(128) NOT NULL,
    job_id VARCHAR(64) NOT NULL,
    action VARCHAR(32) NOT NULL,
    mime_type VARCHAR(128) NOT NULL,
    size_bytes BIGINT NOT NULL,
    chunk_count INTEGER NOT NULL DEFAULT 0,
    quarantined BOOLEAN NOT NULL DEFAULT FALSE,
    actor_id VARCHAR(128) NOT NULL,
    recorded_at TIMESTAMP NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_rj_ocr_usage_f30_tenant_recorded
    ON rj_stirling_pdf_ocr_attachment_usage_f30 (tenant_id, recorded_at DESC);
