-- R43-F37: Cross-Org Federated Sharing & Data Marketplace
-- Uses ANSI OR syntax in CHECK constraints for H2 2.4.240 compatibility.

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_federated_shares_f37 (
    id                VARCHAR(64) PRIMARY KEY,
    tenant_id         VARCHAR(128) NOT NULL,
    idempotency_key   VARCHAR(128) NOT NULL,
    target_org_id     VARCHAR(128) NOT NULL,
    dataset_slug      VARCHAR(128) NOT NULL,
    access_scope      VARCHAR(32) NOT NULL
        CHECK (access_scope = 'READ_ONLY' OR access_scope = 'DERIVATIVE' OR access_scope = 'FULL_SYNC'),
    revenue_share_bps INTEGER NOT NULL
        CHECK (revenue_share_bps >= 0 AND revenue_share_bps <= 10000),
    manifest_sha256   CHAR(64) NOT NULL,
    share_token_hmac  CHAR(64) NOT NULL,
    expires_at        TIMESTAMP WITH TIME ZONE NOT NULL,
    status            VARCHAR(32) NOT NULL
        CHECK (status = 'ACTIVE' OR status = 'PAUSED' OR status = 'REVOKED'),
    payload_sha256    CHAR(64) NOT NULL,
    version           INTEGER NOT NULL DEFAULT 1 CHECK (version >= 1),
    created_by        VARCHAR(128) NOT NULL,
    created_at        TIMESTAMP WITH TIME ZONE NOT NULL,
    updated_at        TIMESTAMP WITH TIME ZONE NOT NULL,
    CONSTRAINT uq_rj_f37_tenant_idempotency UNIQUE (tenant_id, idempotency_key)
);

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_federated_usage_f37 (
    id                VARCHAR(64) PRIMARY KEY,
    tenant_id         VARCHAR(128) NOT NULL,
    share_id          VARCHAR(64),
    operation         VARCHAR(64) NOT NULL,
    actor_id          VARCHAR(128) NOT NULL,
    idempotency_key   VARCHAR(128),
    revenue_share_bps INTEGER NOT NULL DEFAULT 0
        CHECK (revenue_share_bps >= 0 AND revenue_share_bps <= 10000),
    http_status       INTEGER NOT NULL,
    event_type        VARCHAR(128) NOT NULL,
    correlation_id    VARCHAR(128) NOT NULL,
    created_at        TIMESTAMP WITH TIME ZONE NOT NULL,
    CONSTRAINT fk_rj_f37_usage_share FOREIGN KEY (share_id)
        REFERENCES rj_stirling_pdf_federated_shares_f37(id) ON DELETE SET NULL
);

CREATE INDEX IF NOT EXISTS idx_rj_f37_shares_tenant_status_updated
    ON rj_stirling_pdf_federated_shares_f37 (tenant_id, status, updated_at DESC);

CREATE INDEX IF NOT EXISTS idx_rj_f37_shares_tenant_target_org
    ON rj_stirling_pdf_federated_shares_f37 (tenant_id, target_org_id);

CREATE INDEX IF NOT EXISTS idx_rj_f37_usage_tenant_created
    ON rj_stirling_pdf_federated_usage_f37 (tenant_id, created_at DESC);
