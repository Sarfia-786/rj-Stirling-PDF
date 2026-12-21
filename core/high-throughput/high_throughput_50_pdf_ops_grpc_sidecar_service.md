# R43-F01 High-Throughput PDF Operations

- **Owner:** `OWN-02` (`contracts.pdf.ops.http.v1` and `contracts.ocr.job.v1`).
- **HTTP base:** `/api/v2/rj_stirling_pdf/high-throughput-50-pdf-ops-grpc-sidecar`.
- **Storage:** Tenant-scoped JDBC job, audit, artifact and async queue rows.
- **Authorization:** `PlatformAuthGuard` gates read and write routes, including artifact download and status events.

## Implemented local execution

The catalog reserves contracts for 54 operations. Only `rotate-pages`, `strip-metadata`,
`remove-pages` and `crop-pages` are implemented by this PDFBox worker. The catalog marks
only these four with `supportsOfflineFallback`. A reserved gRPC method name is not a
live service. The normal result reports `PDFBOX_LOCAL`, not a gRPC-backed execution.

- `remove-pages`: pass `{"pageNumbers": [2, 4]}`; indexes are distinct, one-based,
  and refer to the document entering that step. At least one page must remain.
- `crop-pages`: pass one or more of `left`, `right`, `top`, or `bottom` as
  nonnegative insets in PDF points, measured from the current crop box for every page.
  Insets must leave a positive area on each page. Cropping changes the visible box;
  it does not redact or erase PDF content.

For a single operation, put these settings in `options`. For a DAG, put them in that node's
`params`. The browser panel currently exposes only rotation and metadata stripping.

## Opt-in JDBC asynchronous HTTP flow

Apply the F01 job, artifact and all queue migrations through `V43_01_5` before enabling
`stirling.r43.f01.async-enabled=true` on a configured JDBC instance. The synchronous
routes remain available.

- `POST /async-jobs` with write authorization, an `Idempotency-Key` and explicit
  `pdfBase64` returns 202 and a `Location`. Poll that resource, or request
  `GET /async-jobs/{id}/events` for live status snapshots.
- Job snapshots include the number of completed operations and total operations.
  Only the current worker lease can report progress. A completed job provides a
  `resultId` for `GET /jobs/{resultId}/artifact`.
- `POST /async-jobs/{id}/cancel` cancels only unclaimed jobs. It does not stop a
  running worker. Transient database failures and expired work are capped at three
  attempts, and terminal jobs clear the stored input bytes.

## gRPC transport boundary

`app/core/src/main/proto/pdf_ops_sidecar_v1.proto` defines the versioned unary
`stirling.r43.pdfops.v1.PdfOpsSidecar/Execute` contract. The Java adapter requires
a trusted CA and a client certificate/private key. It verifies the server name,
uses a 30-second deadline, disables automatic retries and rejects oversized or
invalid PDF envelopes. Its fixture tests a real loopback mTLS connection and
rejects both an untrusted server and an untrusted client.

The HTTP and async workers still use PDFBox locally. The Java gRPC adapter is not
yet connected to either worker and no sidecar service is enabled. The unary wire
contract does not cover large-file streaming. Staging validation and production
throughput have not been measured.
