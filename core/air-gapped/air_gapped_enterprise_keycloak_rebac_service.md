# Air-Gapped Enterprise Keycloak/ReBAC Service (R43-F08)

## Overview

Feature `R43-F08` is a policy management prototype. It stores plugin capability manifests and tenant-scoped audit history; it does not configure a Keycloak realm, start a sandbox, or authorize a PDF operation against a live relationship provider. An `ACTIVE` policy state is a local lifecycle state, not runtime attestation. Successful response envelopes and the SSE snapshot expose `runtimeStatus: MANIFEST_ONLY`. Treat missing status as unknown, never as proof of runtime enforcement.

Configure the same stable, high-entropy `stirling.airgapped.policy.hmac-secret` across service instances through the deployment's secret manager. A missing key returns `503 POLICY_KEY_UNAVAILABLE` for provisioning and activation instead of generating a process-local key. Existing unsigned-by-current-key policies must not be treated as verified merely because their state can be read. Degraded activation accepts only manifest capabilities explicitly marked offline-deterministic, with explicit roles and local endpoint schemes. These checks validate declarations; they do not prove offline execution.

## 4-Layer Architecture

1. **Layer 1 (Persistence)**:
   - Flyway migration `V43_08__create_rj_stirling_pdf_core_f08_state_f08.sql` defines `rj_stirling_pdf_core_f08_state_f08` and child table `rj_stirling_pdf_core_f08_audit_f08` with `ON DELETE CASCADE` and composite uniqueness on `(tenant_id, idempotency_key)`.
   - `AirGappedKeycloakRepository` uses `ObjectProvider<DataSource>` and checks that both tables from V43_08 are readable before serving JDBC requests. Apply the migration with a separate role; the application role only needs SELECT, INSERT, UPDATE and DELETE. Without a `DataSource`, the existing in-memory path is not durable.
2. **Layer 2 (Domain Models & Service)**:
   - `AirGappedKeycloakModels` defines immutable Java records for manifests, capability grants, policy state, audit transitions, and tenant usage snapshots.
   - `AirGappedKeycloakService` enforces Kahn topological DAG validation (rejecting cycles and unknown dependencies with HTTP `400`), rejects outbound URL schemes in manifests in air-gapped mode (allowing only `local://`, `unix://`, `isolate://`, `inproc://`, `mem://`), computes `HmacSHA256` policy digests and `SHA-256` audit hash chains verified with constant-time `MessageDigest.isEqual`, and isolates per-tenant degraded-mode manifest validation via `ConcurrentHashMap.newKeySet()`.
3. **Layer 3 (Fail-Closed REST & SSE API)**:
   - `AirGappedKeycloakController` is mounted at `/api/v2/rj_stirling_pdf/air-gapped-enterprise-keycloak-rebac`.
   - Every endpoint checks the shared read, write, or admin roles using the platform credential guard by default, or the explicitly configured offline Keycloak verifier. The controller delegates `PlatformAuthException` to `authGuard.toErrorResponse(...)`. Raw identity or role headers (`X-Actor-*`, `X-User-*`, `X-Roles`) are never read or trusted.
4. **Layer 4 (Contracts, UI & Verification)**:
   - Canonical JSON Schema, YAML adapter manifest, accessible React/TypeScript panel (`AirGappedKeycloakPanel.tsx`), and JUnit 5 production test suite (`AirGappedKeycloakProductionTest.java`).

## API Endpoints

| Method | Path | Auth Level | Purpose |
| :--- | :--- | :--- | :--- |
| `POST` | `/policies` | `requireWrite` | Record a capability DAG idempotently (`201` created, `200` replay, `409` divergent payload) |
| `GET` | `/policies/{id}` | `requireRead` | Retrieve tenant-scoped policy and audit-chain verification status |
| `PATCH` | `/policies/{id}/lifecycle` | `requireWrite` | Transition policy state with optimistic lock `expectedVersion` (`409` on mismatch) |
| `DELETE` | `/policies/{id}` | `requireWrite` | Cascading delete of policy and audit trail without resurrection |
| `GET` | `/policies/{id}/stream` | `requireRead` | Stream `text/event-stream` snapshot and audit transitions (`com.signet.r43.air_gapped_enterprise_keycloak_rebac.v1`) |
| `GET` | `/usage` | `requireRead` | Retrieve immutable per-tenant usage accounting snapshot |
| `POST` | `/degraded-mode` | `requireAdmin` | Toggle per-tenant degraded manifest validation |


Send an `Idempotency-Key` header (1–128 characters) for provisioning. Existing clients may continue sending the JSON `idempotencyKey` field; if both are present, the values must match. Repeated identical requests for the same tenant/key return the original policy. A different payload for that tenant/key returns 409.

## Optional offline Keycloak identity

This option only authenticates callers of the F08 policy-management API. It does not start a sandbox or evaluate resource relationships. The API still reports `MANIFEST_ONLY` for runtime execution.

- Set `stirling.airgapped.keycloak.enabled=true`, an exact HTTPS realm `issuer`, the expected client `audience`, the server-controlled tenant slug in `tenant`, and a local PEM RSA public-key path in `public-key-file`. All are under the same property prefix. An incomplete enabled configuration fails startup instead of falling back.
- Configure Keycloak to include the policy audience and the corresponding client roles under `resource_access`. Only `stirling-policy-viewer`, `stirling-policy-operator`, and `stirling-policy-admin` on that client map to access. Tenant routing is the deployment's issuer-to-tenant binding, not a token or request tenant claim.
- The verifier uses Spring Security's pinned-key JWT decoder. It does not fetch discovery metadata or keys. Use short-lived access tokens and coordinate key replacement and restart; offline verification does not consult live session revocation. Legacy platform credentials and relationship consistency tokens are not accepted in the enabled mode.

### Reproduce the HTTP contract check

`OfflineKeycloakIdentityTest#mvcRoutesApplyOfflineTenantAndAdminChecks` exercises the real controller routes through Spring MVC. Its normal test run uses signed local fixtures. To run the same assertions with a Keycloak-issued token:

1. Use an isolated test realm. Configure a disposable service-account client with a `stirling-policy` audience mapper and grant its service account the `stirling-policy-admin` client role on that audience. Issue a short-lived bearer access token for the service account, using the test instance's trusted TLS certificate.
2. In a private temporary directory, store the token in `access.token`, the exact realm URL (the issuer) in `issuer`, and the trusted RSA public key exported from that realm in PEM form in `signing.pem`. Do not commit or print the access token. Only a disposable fixture should be used.
3. Run the single method with `-Dstirling.f08.keycloak.fixture-dir=/path/to/private-fixture` set on the test JVM (for Gradle, `JAVA_TOOL_OPTIONS` can pass it through). Expected statuses are 200 for usage and admin update, 403 for a different tenant, and 401 without a bearer token.

When Spring Security's servlet resource-server modules are available (the proprietary and SaaS distributions), enabling offline identity installs a dedicated authenticated, stateless bearer filter chain for only the F08 API. The controller still enforces tenant and role access. Other routes keep their normal chains; Core without the servlet security modules continues to verify the token in the controller. The isolated Spring Security integration test exercises the actual feature chain with a fallback chain. A full hosted proprietary/SaaS deployment smoke test is still required before rollout.
