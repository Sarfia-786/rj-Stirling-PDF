# R43-F01 High-Throughput 50+ PDF Ops gRPC Sidecar Service

- **Owner**: `OWN-02` (`contracts.pdf.ops.http.v1` + `contracts.ocr.job.v1`)
- **Primary Endpoint**: `/api/v2/rj_stirling_pdf/high-throughput-50-pdf-ops-grpc-sidecar`
- **Persistence**: `rj_stirling_pdf_core_f01_state_f01` + `rj_stirling_pdf_core_f01_audit_f01`
- **Security**: Fail-closed `PlatformAuthGuard` (HMAC-SHA256 Bearer, SHA-256 API keys, signed session cookies; raw identity/role headers rejected).
- **Capabilities**: 54-operation PDF catalog, deterministic DAG topological compilation with cycle rejection, PDFBox 3.0.8 execution, SHA-256 audit hash chain, HMAC-SHA256 output receipt, per-tenant SES-2 offline fallback, SSE progress streaming, optimistic locking, and cascading delete.

### Opt-in JDBC asynchronous HTTP flow

Apply `V43_01_2` after the F01 job and artifact migrations, then enable
`stirling.r43.f01.async-enabled=true` only on a configured JDBC instance.
The synchronous endpoints are unchanged. The opt-in worker renews leases while processing.

- `POST /api/v2/rj_stirling_pdf/high-throughput-50-pdf-ops-grpc-sidecar/async-jobs`
  with write authorization, an `Idempotency-Key` and an explicit `pdfBase64` returns
  `202 Accepted`, the job state and a `Location` for polling.
- Poll `GET` on that location with read authorization for the same tenant.
  A completed job provides `resultId` for the existing `/jobs/{resultId}/artifact` route.
- Input must be bounded before submission; queued PDF input is removed when processing ends.
  This flow currently exposes polling, not live event streaming or gRPC.
