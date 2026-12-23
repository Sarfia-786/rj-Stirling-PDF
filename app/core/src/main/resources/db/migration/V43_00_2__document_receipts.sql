CREATE TABLE IF NOT EXISTS rj_document_receipts (
 tenant_id VARCHAR(128) NOT NULL,
 idempotency_key VARCHAR(128) NOT NULL,
 feature VARCHAR(120) NOT NULL,
 record_id VARCHAR(128) NOT NULL,
 actor_id VARCHAR(128) NOT NULL,
 version BIGINT NOT NULL,
 request_digest CHAR(64) NOT NULL,
 result_digest CHAR(64) NOT NULL,
 created_at VARCHAR(40) NOT NULL,
 elapsed_ms BIGINT NOT NULL,
 PRIMARY KEY (tenant_id, idempotency_key)
);
