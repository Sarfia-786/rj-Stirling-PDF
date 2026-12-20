-- R43-F79: Open-Weight AI Model Research persistence schema (ANSI SQL / H2 2.4.240 & PostgreSQL compatible)

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_ai_model_research_f79 (
    id                VARCHAR(64)  NOT NULL,
    tenant_id         VARCHAR(128) NOT NULL,
    idempotency_key   VARCHAR(128) NOT NULL,
    model_name        VARCHAR(200) NOT NULL,
    task_domain       VARCHAR(32)  NOT NULL,
    license_tier      VARCHAR(32)  NOT NULL,
    parameter_count_m INTEGER      NOT NULL,
    local_quantized   BOOLEAN      NOT NULL DEFAULT TRUE,
    eval_hmac         VARCHAR(64)  NOT NULL,
    status            VARCHAR(32)  NOT NULL,
    payload_sha256    VARCHAR(64)  NOT NULL,
    version           INTEGER      NOT NULL DEFAULT 1,
    created_by        VARCHAR(128) NOT NULL,
    created_at        TIMESTAMP    NOT NULL,
    updated_at        TIMESTAMP    NOT NULL,
    PRIMARY KEY (id),
    CONSTRAINT uq_r79_tenant_idempotency UNIQUE (tenant_id, idempotency_key),
    CONSTRAINT chk_r79_task_domain CHECK (
        task_domain = 'OCR'
        OR task_domain = 'LAYOUT_PARSE'
        OR task_domain = 'REDACTION_NER'
        OR task_domain = 'SUMMARIZATION'
    ),
    CONSTRAINT chk_r79_license_tier CHECK (
        license_tier = 'APACHE_2'
        OR license_tier = 'MIT'
        OR license_tier = 'COMMERCIAL_OPEN'
        OR license_tier = 'RESEARCH_ONLY'
    ),
    CONSTRAINT chk_r79_parameter_count_m CHECK (
        parameter_count_m >= 1 AND parameter_count_m <= 500000
    ),
    CONSTRAINT chk_r79_status CHECK (
        status = 'BENCHMARKING'
        OR status = 'APPROVED'
        OR status = 'REJECTED'
        OR status = 'ARCHIVED'
    ),
    CONSTRAINT chk_r79_version CHECK (version >= 1)
);

CREATE INDEX IF NOT EXISTS idx_r79_research_tenant_status
    ON rj_stirling_pdf_ai_model_research_f79 (tenant_id, status);

CREATE INDEX IF NOT EXISTS idx_r79_research_tenant_domain
    ON rj_stirling_pdf_ai_model_research_f79 (tenant_id, task_domain);

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_ai_model_usage_f79 (
    id                VARCHAR(64)  NOT NULL,
    tenant_id         VARCHAR(128) NOT NULL,
    model_id          VARCHAR(64)  NOT NULL,
    operation         VARCHAR(64)  NOT NULL,
    actor_id          VARCHAR(128) NOT NULL,
    idempotency_key   VARCHAR(128) NOT NULL,
    parameter_count_m INTEGER      NOT NULL,
    http_status       INTEGER      NOT NULL,
    event_type        VARCHAR(64)  NOT NULL,
    correlation_id    VARCHAR(128) NOT NULL,
    created_at        TIMESTAMP    NOT NULL,
    PRIMARY KEY (id),
    CONSTRAINT fk_r79_usage_model FOREIGN KEY (model_id)
        REFERENCES rj_stirling_pdf_ai_model_research_f79 (id)
        ON DELETE CASCADE,
    CONSTRAINT chk_r79_usage_param_count CHECK (
        parameter_count_m >= 1 AND parameter_count_m <= 500000
    )
);

CREATE INDEX IF NOT EXISTS idx_r79_usage_tenant_model
    ON rj_stirling_pdf_ai_model_usage_f79 (tenant_id, model_id, created_at);
