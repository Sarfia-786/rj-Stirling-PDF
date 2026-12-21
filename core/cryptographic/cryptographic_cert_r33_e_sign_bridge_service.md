# R43-F06: Cryptographic Cert & R33 E-Sign Bridge

- **API Base Path**: `/api/v2/rj_stirling_pdf/cryptographic-cert-r33-e-sign-bridge`
- **Event Type**: `com.signet.r43.cryptographic_cert_r33_e_sign_bridge.v1`
- **Primary Table**: `rj_stirling_pdf_core_f06_state_f06` (audit chain: `rj_stirling_pdf_core_f06_audit_f06`)
- **Signing boundary**: Certificate-backed signing and verification return HTTP 503 until an approved provider is integrated. The application does not create an ephemeral production signing key. A detached receipt in a local test is not a signed PDF or verified certificate.
- **Federated Query Planner**: Tenant-scoped predicate pushdown (state + tag intersection) ranked by Reciprocal Rank Fusion (`k = 60`).
- **Isolation & Safety**: Fail-closed `PlatformAuthGuard`, per-tenant degraded mode without offline signing, optimistic locking (`version`), composite `(tenant_id, idempotency_key)` uniqueness, and cascading delete without resurrection.
