# R43-F09: R22 Authzed ReBAC & Tenant Isolation Service

## Overview

`R22RebacService` and `R22RebacController` implement tenant-isolated Relationship-Based Access Control (ReBAC) graph evaluation, cryptographic ZedToken issuance/verification, per-tenant adaptive token-bucket rate limiting, SHA-256 tamper-evident audit hash chaining, and per-tenant `[SES-2]` read-only degraded-mode fallback.

- **Base Path**: `/api/v2/rj_stirling_pdf/r22-authzed-rebac-tenant-isolation`
- **Canonical Event Type**: `com.signet.r43.r22_authzed_rebac_tenant_isolation.v1`
- **Primary Table**: `rj_stirling_pdf_reliability_incidents_f09`
- **Audit Table**: `rj_stirling_pdf_reliability_audit_f09`

## Security & Tenant Isolation

1. **Centralized Fail-Closed Authentication**: Every HTTP and SSE endpoint delegates exclusively to `PlatformAuthGuard` (`requireRead`, `requireWrite`, `requireAdmin`). Raw `X-Actor-*`, `X-User-*`, and `X-Roles` headers are ignored.
2. **Zero Cross-Tenant IDOR Leakage**: Tuples, decision records, audit trails, rate-limit buckets, usage counters, and degraded-mode flags are strictly partitioned by the authenticated `principal.tenantId()`. Attempting to read, resolve, stream, or delete another tenant's decision record returns `403 CROSS_TENANT_FORBIDDEN`.
3. **Cryptographic Integrity**:
   - **ZedTokens**: Issued with `HmacSHA256` over tenant-bound claims (`tid`, `rev`, `iat`, `exp`, `jti`) and verified in constant time using `MessageDigest.isEqual`.
   - **Audit Hash Chain**: Every state transition links to the prior `SHA-256` digest starting from the 64-zero genesis checksum.

## ReBAC Relation Graph

Tuples are scoped to `(tenantId, objectType, objectId, relation, subjectId)` with transitive inheritance:

- `owner` implies `owner`, `editor`, and `viewer`
- `editor` implies `editor` and `viewer`
- `viewer` implies `viewer`

## Reliability Controls

- **Idempotency**: Composite `UNIQUE (tenant_id, idempotency_key)` replays identical payloads (`200 OK`, `replayed: true`) and rejects divergent payloads (`409 IDEMPOTENCY_CONFLICT`).
- **Optimistic Locking**: `PATCH /checks/{id}/resolve` requires `expectedVersion` matching the persisted `version`, returning `409 OPTIMISTIC_LOCK_CONFLICT` on stale updates.
- **Cascading Delete**: `DELETE /checks/{id}` atomically removes child audit rows and the parent decision record without resurrection.
- **Per-Tenant Token Bucket**: Independent per-tenant capacity and refill prevent noisy-neighbor starvation; exhaustion fails closed with `429 RATE_LIMIT_EXCEEDED` and a `Retry-After` header.
- **Per-Tenant `[SES-2]` Degraded Mode**: Admin-toggled per tenant via `POST /degraded-mode`. Blocks tuple writes (`503 DEGRADED_READ_ONLY`) while evaluating permission checks fail-closed against that tenant's cached tuple snapshot (`degradedFallbackUsed: true`), leaving other tenants unaffected.

## Endpoints

| Method | Path | Role Tier | Description |
| :--- | :--- | :--- | :--- |
| `POST` | `/tuples` | WRITE | Upsert a tenant-scoped ReBAC tuple and issue a signed ZedToken |
| `POST` | `/checks` | WRITE | Evaluate permission with idempotency, rate limiting, and audit persistence |
| `GET` | `/checks/{id}` | READ | Retrieve a tenant-owned decision record and its SHA-256 audit chain |
| `PATCH` | `/checks/{id}/resolve` | WRITE | Transition record state under optimistic locking |
| `DELETE` | `/checks/{id}` | WRITE | Cascade-delete a decision record and its audit trail |
| `GET` | `/checks/{id}/stream` | READ | Stream decision and audit events over Server-Sent Events (`text/event-stream`) |
| `GET` | `/usage` | READ | Retrieve immutable per-tenant usage and bucket telemetry |
| `POST` | `/degraded-mode` | ADMIN | Toggle per-tenant `[SES-2]` degraded read-only fallback mode |
