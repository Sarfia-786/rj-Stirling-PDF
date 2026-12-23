-- Flyway migration V43_57: Corrupt & Truncated PDF XRef Repair (R43-F57, Part of #6)
-- Uses ANSI OR syntax in CHECK constraints for H2 2.4.240 and PostgreSQL compatibility.

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_xref_repairs_f57 (
    id                      VARCHAR(64)    NOT NULL,
    tenant_id               VARCHAR(128)   NOT NULL,
    idempotency_key         VARCHAR(255)   NOT NULL,
    source_doc_sha256       VARCHAR(64)    NOT NULL,
    repair_mode             VARCHAR(32)    NOT NULL,
    recovered_objects_count INT            NOT NULL DEFAULT 0,
    linearize_output        BOOLEAN        NOT NULL DEFAULT FALSE,
    repair_hmac             VARCHAR(64)    NOT NULL,
    status                  VARCHAR(32)    NOT NULL DEFAULT 'QUEUED',
    payload_sha256          VARCHAR(64)    NOT NULL,
    version                 INT            NOT NULL DEFAULT 1,
    created_by              VARCHAR(128)   NOT NULL,
    created_at              TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at              TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT pk_rj_stirling_pdf_xref_repairs_f57 PRIMARY KEY (id),
    CONSTRAINT uq_rj_xref_repairs_f57_tenant_idem UNIQUE (tenant_id, idempotency_key),
    CONSTRAINT chk_rj_xref_repairs_f57_mode CHECK (
        repair_mode = 'XREF_REBUILD'
        OR repair_mode = 'STREAM_RECOVER'
        OR repair_mode = 'TRUNCATION_SALVAGE'
        OR repair_mode = 'DEEP_HEURISTIC'
    ),
    CONSTRAINT chk_rj_xref_repairs_f57_recovered_count CHECK (
        recovered_objects_count >= 0 AND recovered_objects_count <= 1000000
    ),
    CONSTRAINT chk_rj_xref_repairs_f57_status CHECK (
        status = 'QUEUED'
        OR status = 'REPAIRED'
        OR status = 'PARTIAL'
        OR status = 'UNRECOVERABLE'
    ),
    CONSTRAINT chk_rj_xref_repairs_f57_version CHECK (version >= 1)
);

CREATE INDEX IF NOT EXISTS idx_rj_xref_repairs_f57_tenant_created
    ON rj_stirling_pdf_xref_repairs_f57 (tenant_id, created_at DESC);

CREATE INDEX IF NOT EXISTS idx_rj_xref_repairs_f57_tenant_status
    ON rj_stirling_pdf_xref_repairs_f57 (tenant_id, status);

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_xref_repair_usage_f57 (
    id                      VARCHAR(64)    NOT NULL,
    tenant_id               VARCHAR(128)   NOT NULL,
    repair_id               VARCHAR(64)    NOT NULL,
    operation               VARCHAR(64)    NOT NULL,
    actor_id                VARCHAR(128)   NOT NULL,
    idempotency_key         VARCHAR(255)   NOT NULL,
    recovered_objects_count INT            NOT NULL DEFAULT 0,
    http_status             INT            NOT NULL,
    event_type              VARCHAR(128)   NOT NULL,
    correlation_id          VARCHAR(128)   NOT NULL,
    created_at              TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT pk_rj_stirling_pdf_xref_repair_usage_f57 PRIMARY KEY (id),
    CONSTRAINT fk_rj_xref_repair_usage_f57_repair
        FOREIGN KEY (repair_id)
        REFERENCES rj_stirling_pdf_xref_repairs_f57 (id)
        ON DELETE CASCADE,
    CONSTRAINT chk_rj_xref_repair_usage_f57_recovered_count CHECK (
        recovered_objects_count >= 0 AND recovered_objects_count <= 1000000
    ),
    CONSTRAINT chk_rj_xref_repair_usage_f57_http_status CHECK (
        http_status >= 100 AND http_status <= 599
    )
);

CREATE INDEX IF NOT EXISTS idx_rj_xref_repair_usage_f57_tenant_repair
    ON rj_stirling_pdf_xref_repair_usage_f57 (tenant_id, repair_id, created_at DESC);
