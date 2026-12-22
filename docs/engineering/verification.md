# Engineering Verification & 4-Layer Production Standard

This document defines the canonical verification baseline for `rj-Stirling-PDF` (`main`). All pull requests and local release bundles MUST pass these checks before merge.

## 1. Mandatory 4-Layer Vertical Completion Standard

Every feature (`R43-F01`–`R43-F80`) MUST be implemented across all four vertical layers:

1. **Layer 1 — Real Persistence & Schema**: Normalized SQL DDL migration under `app/core/src/main/resources/db/migrations/` and JDBC-backed repository with primary keys, composite `(tenant_id, idempotency_key)` unique constraints, and optimistic version locking (`version`).
2. **Layer 2 — Production Domain Logic & Cryptography**: Real standard cryptography only (`HMAC-SHA256`, `SHA-256`, `AES-256-GCM`, constant-time `MessageDigest.isEqual`). Zero FNV-1a, zero MD5, zero global cross-tenant degraded-mode singletons, server-measured latency, cascading deletes, DAG cycle validation, and immutable usage accounting.
3. **Layer 3 — Fail-Closed Authenticated API & RBAC**: Every v2 controller MUST authenticate exclusively via `stirling.software.SPDF.platform.auth.PlatformAuthGuard` (verified HMAC-SHA256 Bearer token, SHA-256 API key, or signed session cookie). Raw identity/role headers (`X-Tenant-Id`, `X-Actor-Id`, `X-Principal-Id`, `X-Actor-Roles`, `X-Principal-Roles`, `X-Actor-Permissions`) are NEVER trusted for authentication or authorization.
4. **Layer 4 — Accessible Production UI & Positive/Negative Regression Tests**: Accessible React/TypeScript components under `frontend/src/editor/core/` with loading, empty, error, and active/degraded states, plus JUnit 5 positive and negative tests emitting a machine-readable JSON report validated by `scripts/ci/verify-pr-evidence.mjs`.

## 2. Canonical Local & CI Baseline Commands

```bash
# 1. Java formatting check (Spotless + google-java-format)
STIRLING_FLAVOR=core ./gradlew spotlessCheck --no-daemon

# 2. Policy & PR evidence validator tests
node --test scripts/ci/verify-pr-evidence.test.mjs

# 3. Module boundary + platform auth + feature regression tests
STIRLING_FLAVOR=core ./gradlew :common:test --tests "stirling.software.common.architecture.ArchitectureTest" \
  :stirling-pdf:test --tests "stirling.software.SPDF.platform.auth.*" --no-daemon

# 4. Multi-flavor compilation gate (core + proprietary)
STIRLING_FLAVOR=core ./gradlew build -PnoSpotless -x test --no-daemon
STIRLING_FLAVOR=proprietary ./gradlew build -PnoSpotless -x test --no-daemon

# 5. Machine-readable test report verification (fail-closed)
node scripts/ci/verify-pr-evidence.mjs --test-report <report.json>
```

## 3. Master Tracker Safety Rule

Issues `#5` and `#6` are master roadmap trackers. NEVER write `Closes #5`, `Fixes #5`, `Resolves #5`, `Closes #6`, `Fixes #6`, or `Resolves #6` in any commit message or PR body. Always reference:

```text
Part of #5 (R43-F01, R43-F02, ...)
Part of #6 (R43-F41, R43-F42, ...)
```

## 4. Mandatory Positive + Negative Testing Proof

Every PR MUST include both positive workflow assertions and negative/before-fix proofs:
- `401 UNAUTHENTICATED` on missing, tampered, expired, or spoofed-header-only requests
- `403 TENANT_MISMATCH` / `403 TENANT_HEADER_MISMATCH` / `403 FORBIDDEN_ROLE` on cross-tenant access, contradicting `X-Tenant-Id`, empty roles, or insufficient role tier
- `400` on malformed payloads, cyclic DAGs, or SSRF targets
- `409` on optimistic version or divergent `Idempotency-Key` conflicts
