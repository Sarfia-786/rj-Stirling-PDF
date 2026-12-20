# R43-F02 R34 Neural OCR & Permanent PII Redaction Service

- **Owner**: `OWN-02` (`contracts.pdf.ops.http.v1` + `contracts.ocr.job.v1`)
- **Primary Endpoint**: `/api/v2/rj_stirling_pdf/r34-neural-ocr-permanent-pii-redaction`
- **Persistence**: `rj_stirling_pdf_core_f02_state_f02` + `rj_stirling_pdf_core_f02_audit_f02`
- **Capabilities**: Streaming PDFBox text extraction + permanent stream scrubbing, SSN/EMAIL/CARD/PHONE PII redaction, deterministic per-tenant cache, SHA-256 audit chain, HMAC-SHA256 output receipt, per-tenant degraded fallback, and fail-closed `PlatformAuthGuard` enforcement.
