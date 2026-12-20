-- R43-F29: R02 Multilingual TTS & R10 Voice Command Mode (Part of #5)
-- Production schema for voice synthesis jobs, cascading lifecycle events, and immutable usage ledger.

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_voice_tts_jobs_f29 (
    id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(128) NOT NULL,
    idempotency_key VARCHAR(128) NOT NULL,
    text_content TEXT NOT NULL,
    locale VARCHAR(16) NOT NULL,
    voice_id VARCHAR(128) NOT NULL,
    speed_rate DOUBLE PRECISION NOT NULL,
    ssml_mode BOOLEAN NOT NULL DEFAULT FALSE,
    command_intent VARCHAR(64) NOT NULL DEFAULT 'NONE',
    audio_sha256 VARCHAR(64) NOT NULL,
    duration_ms BIGINT NOT NULL,
    status VARCHAR(32) NOT NULL,
    payload_sha256 VARCHAR(64) NOT NULL,
    version BIGINT NOT NULL DEFAULT 1,
    created_by VARCHAR(128) NOT NULL,
    created_at TIMESTAMP NOT NULL,
    updated_at TIMESTAMP NOT NULL,
    CONSTRAINT uq_rj_stirling_pdf_voice_tts_jobs_f29_tenant_idem
        UNIQUE (tenant_id, idempotency_key)
);

CREATE INDEX IF NOT EXISTS idx_rj_stirling_pdf_voice_tts_jobs_f29_tenant
    ON rj_stirling_pdf_voice_tts_jobs_f29 (tenant_id, created_at);

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_voice_tts_events_f29 (
    id VARCHAR(64) PRIMARY KEY,
    job_id VARCHAR(64) NOT NULL,
    tenant_id VARCHAR(128) NOT NULL,
    event_type VARCHAR(160) NOT NULL,
    payload_json TEXT NOT NULL,
    correlation_id VARCHAR(128) NOT NULL,
    occurred_at TIMESTAMP NOT NULL,
    CONSTRAINT fk_rj_stirling_pdf_voice_tts_events_f29_job
        FOREIGN KEY (job_id)
        REFERENCES rj_stirling_pdf_voice_tts_jobs_f29 (id)
        ON DELETE CASCADE
);

CREATE INDEX IF NOT EXISTS idx_rj_stirling_pdf_voice_tts_events_f29_job
    ON rj_stirling_pdf_voice_tts_events_f29 (job_id, occurred_at);

CREATE INDEX IF NOT EXISTS idx_rj_stirling_pdf_voice_tts_events_f29_tenant
    ON rj_stirling_pdf_voice_tts_events_f29 (tenant_id, occurred_at);

-- Immutable usage ledger: intentionally has no cascading foreign key so audit/billing records
-- remain intact after job deletion.
CREATE TABLE IF NOT EXISTS rj_stirling_pdf_voice_tts_usage_f29 (
    id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(128) NOT NULL,
    job_id VARCHAR(64) NOT NULL,
    principal_id VARCHAR(128) NOT NULL,
    operation VARCHAR(64) NOT NULL,
    locale VARCHAR(16) NOT NULL,
    character_count INTEGER NOT NULL,
    duration_ms BIGINT NOT NULL,
    audio_sha256 VARCHAR(64) NOT NULL,
    recorded_at TIMESTAMP NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_rj_stirling_pdf_voice_tts_usage_f29_tenant
    ON rj_stirling_pdf_voice_tts_usage_f29 (tenant_id, recorded_at);
