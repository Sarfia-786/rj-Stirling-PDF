# R43-F02 R34 Neural OCR & Permanent PII Redaction Service

- **Owner**: `OWN-02` (`contracts.pdf.ops.http.v1` + `contracts.ocr.job.v1`)
- **Primary Endpoint**: `/api/v2/rj_stirling_pdf/r34-neural-ocr-permanent-pii-redaction`
- **Persistence**: `rj_stirling_pdf_core_f02_state_f02` + `rj_stirling_pdf_core_f02_audit_f02`
- **Capabilities**: Streaming PDFBox text extraction + permanent stream scrubbing, SSN/EMAIL/CARD/PHONE PII redaction, deterministic per-tenant cache, SHA-256 audit chain, HMAC-SHA256 output receipt, per-tenant degraded fallback, and fail-closed `PlatformAuthGuard` enforcement.

PDF input currently uses the embedded text layer, not image OCR. A file with no
pages, or with any page that has no extractable text (including image-only scans
and blank pages), is rejected with HTTP 400 before a result is stored. This also
applies to mixed documents that contain such a page. Embedded text alone does
not establish that text visible in images has been reviewed. Do not use this
implementation to certify visual redaction until the image OCR path is verified.
