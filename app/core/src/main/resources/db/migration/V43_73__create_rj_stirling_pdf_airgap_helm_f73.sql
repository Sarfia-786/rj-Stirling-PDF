-- R43-F73: Sovereign Air-Gapped K8s Helm Suite (Part of #6)
-- ANSI-SQL compatible schema for H2 2.4.240 and PostgreSQL.

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_airgap_helm_f73 (
    id VARCHAR(64) NOT NULL,
    tenant_id VARCHAR(128) NOT NULL,
    idempotency_key VARCHAR(128) NOT NULL,
    release_name VARCHAR(128) NOT NULL,
    k8s_namespace VARCHAR(128) NOT NULL,
    registry_mirror_uri VARCHAR(512) NOT NULL,
    replica_count INTEGER NOT NULL,
    fips_strict_mode BOOLEAN NOT NULL DEFAULT TRUE,
    egress_deny_all BOOLEAN NOT NULL DEFAULT TRUE,
    manifest_hmac VARCHAR(128) NOT NULL,
    status VARCHAR(32) NOT NULL,
    payload_sha256 VARCHAR(64) NOT NULL,
    version BIGINT NOT NULL DEFAULT 1,
    created_by VARCHAR(128) NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL,
    CONSTRAINT pk_rj_stirling_pdf_airgap_helm_f73 PRIMARY KEY (id),
    CONSTRAINT uq_r73_airgap_helm_tenant_idem UNIQUE (tenant_id, idempotency_key),
    CONSTRAINT chk_r73_airgap_helm_replicas CHECK (replica_count >= 1 AND replica_count <= 100),
    CONSTRAINT chk_r73_airgap_helm_status CHECK (
        status = 'DRAFT' OR status = 'RENDERED' OR status = 'VERIFIED' OR status = 'DEPLOYED'
    )
);

CREATE INDEX IF NOT EXISTS idx_r73_airgap_helm_tenant_status
    ON rj_stirling_pdf_airgap_helm_f73 (tenant_id, status, updated_at);

CREATE INDEX IF NOT EXISTS idx_r73_airgap_helm_tenant_release
    ON rj_stirling_pdf_airgap_helm_f73 (tenant_id, release_name, k8s_namespace);

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_airgap_helm_usage_f73 (
    id VARCHAR(64) NOT NULL,
    tenant_id VARCHAR(128) NOT NULL,
    release_id VARCHAR(64) NOT NULL,
    operation VARCHAR(64) NOT NULL,
    actor_id VARCHAR(128) NOT NULL,
    idempotency_key VARCHAR(128) NOT NULL,
    replica_count INTEGER NOT NULL,
    http_status INTEGER NOT NULL,
    event_type VARCHAR(64) NOT NULL,
    correlation_id VARCHAR(128) NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
    CONSTRAINT pk_rj_stirling_pdf_airgap_helm_usage_f73 PRIMARY KEY (id),
    CONSTRAINT fk_r73_airgap_helm_usage_release
        FOREIGN KEY (release_id)
        REFERENCES rj_stirling_pdf_airgap_helm_f73 (id)
        ON DELETE CASCADE
);

CREATE INDEX IF NOT EXISTS idx_r73_airgap_helm_usage_tenant_created
    ON rj_stirling_pdf_airgap_helm_usage_f73 (tenant_id, created_at);

CREATE INDEX IF NOT EXISTS idx_r73_airgap_helm_usage_release
    ON rj_stirling_pdf_airgap_helm_usage_f73 (release_id);
