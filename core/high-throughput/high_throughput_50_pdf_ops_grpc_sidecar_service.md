# R43-F01 High-Throughput PDF Operations

- **Owner:** `OWN-02` (`contracts.pdf.ops.http.v1` and `contracts.ocr.job.v1`).
- **HTTP base:** `/api/v2/rj_stirling_pdf/high-throughput-50-pdf-ops-grpc-sidecar`.
- **Storage:** Tenant-scoped JDBC job, audit, artifact and async queue rows.
- **Authorization:** `PlatformAuthGuard` gates read and write routes, including artifact download and status events.

## Implemented local execution

The catalog reserves contracts for 54 operations. Only `rotate-pages`, `strip-metadata`,
`remove-pages` and `crop-pages` are implemented by this PDFBox worker. The catalog marks
only these four with `supportsOfflineFallback`. A reserved gRPC method name is not a
live service. Results report `PDFBOX_LOCAL` when executed through the local worker.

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
routes remain available. Apply the SQL as a migration role before starting the worker.
The runtime role needs read/write access to the F01 tables, not schema creation
privileges, when the schema has already been applied.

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

PDFBox remains the default. To opt in, configure `stirling.r43.f01.grpc.enabled=true`
and the `host`, `port`, `ca-file`, `client-cert-file`, and `client-key-file`
properties under `stirling.r43.f01.grpc`. Use a trusted internal provider only:
it receives PDF bytes and the authorized tenant ID. With this flag, both HTTP and
queued jobs may use gRPC for plans consisting entirely of rotation or metadata
stripping, and only with an explicit input PDF. A tenant in degraded mode stays local.

Provider overload or deadline exhaustion falls back to PDFBox. A trust, permission,
or invalid-response error is not silently replaced with a successful job. The
service validates the returned PDF before recording completion. The RPC reports
the confirmed step count at completion; it does not stream intermediate steps.

There is no bundled production provider or large-file streaming yet. Staging and
production throughput have not been measured.
