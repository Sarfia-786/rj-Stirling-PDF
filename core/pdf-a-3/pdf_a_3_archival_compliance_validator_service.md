# PDF/A-3 Archival & Compliance Validator (R43-F04)

## Overview

`PdfA3ValidatorService` validates PDF documents against ISO 19005-3 (PDF/A-3A, PDF/A-3B, PDF/A-3U) archival rules using the existing veraPDF 1.30.2 provider with the exact requested profile. It records the validator’s rule and location information and keeps the existing audit chain and webhook receipt.

## Architecture

- **Layer 1 (Storage)**: Flyway migration `V43_04__create_rj_stirling_pdf_core_f04_state_f04.sql` defines `rj_stirling_pdf_core_f04_state_f04` (with composite unique key `(tenant_id, idempotency_key)` and optimistic locking `version`) and cascading child table `rj_stirling_pdf_core_f04_audit_f04`. `PdfA3ValidatorRepository` uses standard JDBC (`javax.sql.DataSource` via `ObjectProvider`) with automatic DDL initialization and a thread-safe in-memory mirror when no `DataSource` bean is registered.
- **Layer 2 (Domain & Validation Engine)**:
  - `PDFA3-VERAPDF-PASS` and `PDFA3-VERAPDF-FAIL` distinguish completed conformance verdicts for the requested profile. Validation results include up to 100 detailed rule findings.
  - `PDFA3-NOT-VERIFIED` means no authoritative verdict was available, such as when degraded mode is active or the provider cannot safely check the file. The API boolean `compliant` is false in that case, but it is not counted as a confirmed failure.
  - **SSRF Protection**: Rejects non-HTTPS webhook URLs, `localhost`, loopback (`127.0.0.1`, `::1`), RFC1918 private networks (`10.*`, `172.16-31.*`, `192.168.*`), and link-local addresses (`169.254.*`).
  - **Per-Tenant Degraded Mode**: Isolated per tenant via `ConcurrentHashMap.newKeySet()`, providing a deterministic, non-certifying header/trailer/catalog check when enabled by a tenant admin.
- **Layer 3 (Fail-Closed API)**: `PdfA3ValidatorController` exposes REST and SSE (`text/event-stream`) endpoints under `/api/v2/rj_stirling_pdf/pdf-a-3-archival-compliance-validator`. Every endpoint enforces authentication, tenant isolation, and RBAC exclusively through `PlatformAuthGuard`.
- **Event Contract**: Emits `com.signet.r43.pdf_a_3_archival_compliance_validator.v1` on validation and state transitions.
