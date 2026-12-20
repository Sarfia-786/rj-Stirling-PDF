-- R43-F20: Stripe/Usage Metering & Self-Serve Billing schema (PostgreSQL & H2 compatible)

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_billing_entitlements_f20 (
    id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(128) NOT NULL,
    idempotency_key VARCHAR(128) NOT NULL,
    plan_tier VARCHAR(32) NOT NULL,
    billing_period VARCHAR(32) NOT NULL,
    monthly_quota_units BIGINT NOT NULL,
    consumed_units BIGINT NOT NULL DEFAULT 0,
    overage_units BIGINT NOT NULL DEFAULT 0,
    hard_cap_enabled BOOLEAN NOT NULL DEFAULT TRUE,
    entitlement_status VARCHAR(32) NOT NULL,
    stripe_customer_ref VARCHAR(128),
    payload_sha256 VARCHAR(64) NOT NULL,
    version BIGINT NOT NULL DEFAULT 1,
    created_by VARCHAR(128) NOT NULL,
    created_at TIMESTAMP NOT NULL,
    updated_at TIMESTAMP NOT NULL,
    CONSTRAINT uq_r20_entitlements_tenant_idem UNIQUE (tenant_id, idempotency_key)
);

CREATE INDEX IF NOT EXISTS idx_r20_entitlements_tenant
    ON rj_stirling_pdf_billing_entitlements_f20 (tenant_id);

CREATE TABLE IF NOT EXISTS rj_stirling_pdf_billing_meter_events_f20 (
    id VARCHAR(64) PRIMARY KEY,
    entitlement_id VARCHAR(64) NOT NULL,
    tenant_id VARCHAR(128) NOT NULL,
    metric_name VARCHAR(64) NOT NULL,
    window_bucket VARCHAR(32) NOT NULL,
    units_delta BIGINT NOT NULL,
    overage_delta BIGINT NOT NULL DEFAULT 0,
    recorded_by VARCHAR(128) NOT NULL,
    recorded_at TIMESTAMP NOT NULL,
    CONSTRAINT fk_r20_meter_entitlement
        FOREIGN KEY (entitlement_id)
        REFERENCES rj_stirling_pdf_billing_entitlements_f20 (id)
        ON DELETE CASCADE
);

CREATE INDEX IF NOT EXISTS idx_r20_meter_events_entitlement_window
    ON rj_stirling_pdf_billing_meter_events_f20 (entitlement_id, window_bucket);

CREATE INDEX IF NOT EXISTS idx_r20_meter_events_tenant
    ON rj_stirling_pdf_billing_meter_events_f20 (tenant_id);

-- Immutable append-only usage and billing audit ledger (intentionally no cascading delete)
CREATE TABLE IF NOT EXISTS rj_stirling_pdf_billing_usage_f20 (
    id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(128) NOT NULL,
    entitlement_id VARCHAR(64),
    event_type VARCHAR(64) NOT NULL,
    cloud_event_type VARCHAR(128) NOT NULL,
    actor_id VARCHAR(128) NOT NULL,
    units_delta BIGINT NOT NULL DEFAULT 0,
    payload_json TEXT NOT NULL,
    correlation_id VARCHAR(128) NOT NULL,
    recorded_at TIMESTAMP NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_r20_usage_ledger_tenant_time
    ON rj_stirling_pdf_billing_usage_f20 (tenant_id, recorded_at);
