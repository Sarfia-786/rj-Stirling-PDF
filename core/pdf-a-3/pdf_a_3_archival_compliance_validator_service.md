# PDF/A-3 Archival & Compliance Validator (R43-F04)

## Overview

`PdfA3ValidatorService` validates PDF documents against ISO 19005-3 (PDF/A-3A, PDF/A-3B, PDF/A-3U) archival rules using Apache PDFBox 3.0.8 (`Loader.loadPDF(byte[])`) with source-span grounding, calibrated confidence scoring, tamper-evident SHA-256 audit chaining, HMAC-SHA256 webhook signing, and per-tenant degraded-mode fallback.

## Architecture

- **Layer 1 (Storage)**: Flyway migration `V43_04__create_rj_stirling_pdf_core_f04_state_f04.sql` defines `rj_stirling_pdf_core_f04_state_f04` (with composite unique key `(tenant_id, idempotency_key)` and optimistic locking `version`) and cascading child table `rj_stirling_pdf_core_f04_audit_f04`. `PdfA3ValidatorRepository` uses standard JDBC (`javax.sql.DataSource` via `ObjectProvider`) with automatic DDL initialization and a thread-safe in-memory mirror when no `DataSource` bean is registered.
- **Layer 2 (Domain & Validation Engine)**:
  - `PDFA3-STRUCT-001`: Verifies `%PDF-` header, document catalog, and page tree (`object:catalog/pages`).
  - `PDFA3-XMP-002`: Inspects `PDMetadata` XMP stream for `pdfaid:part=3` and `pdfaid:conformance` (`object:catalog/stream:metadata`).
  - `PDFA3-FONT-003`: Iterates page resources to verify all referenced fonts are embedded (`page:<n>/font:<key>`).
  - `PDFA3-ICC-004`: Verifies ICC `PDOutputIntent` destination profile stream (`object:catalog/outputIntents`).
  - `PDFA3-AF-005`: Verifies ISO 19005-3 `AFRelationship` entries on embedded file attachments (`object:catalog/names/embeddedFiles:<name>`).
  - **SSRF Protection**: Rejects non-HTTPS webhook URLs, `localhost`, loopback (`127.0.0.1`, `::1`), RFC1918 private networks (`10.*`, `172.16-31.*`, `192.168.*`), and link-local addresses (`169.254.*`).
  - **Per-Tenant Degraded Mode**: Isolated per tenant via `ConcurrentHashMap.newKeySet()`, providing a `<35ms` deterministic header/trailer/catalog check when enabled by a tenant admin.
- **Layer 3 (Fail-Closed API)**: `PdfA3ValidatorController` exposes REST and SSE (`text/event-stream`) endpoints under `/api/v2/rj_stirling_pdf/pdf-a-3-archival-compliance-validator`. Every endpoint enforces authentication, tenant isolation, and RBAC exclusively through `PlatformAuthGuard`.
- **Event Contract**: Emits `com.signet.r43.pdf_a_3_archival_compliance_validator.v1` on validation and state transitions.
