# R43-F05: Batch Watermarking, Bates & Merge Engine

## Overview

The Batch Watermarking, Bates & Merge Engine provides deterministic multi-PDF merging, diagonal watermark stamping, and sequential Bates numbering (`PREFIX-00001`, `PREFIX-00002`, ...) backed by Apache PDFBox 3.0.8, JDBC persistence, fail-closed authentication, and cryptographic output receipts.

## Architecture (4-Layer Production Contract)

1. **Layer 1 — Persistence (`V43_05__create_rj_stirling_pdf_core_f05_state_f05.sql`, `BatchWatermarkBatesRepository`)**
   - Uses standard `javax.sql.DataSource` via `ObjectProvider<DataSource>` with automatic DDL initialization on first connection and a thread-safe in-memory mirror when no `DataSource` bean is active.
   - Enforces composite `(tenant_id, idempotency_key)` uniqueness, optimistic locking on `version`, and cascading deletes across `rj_stirling_pdf_core_f05_state_f05` and `rj_stirling_pdf_core_f05_audit_f05` without resurrecting deleted jobs.

2. **Layer 2 — Domain Engine (`BatchWatermarkBatesModels`, `BatchWatermarkBatesService`)**
   - **PDFBox 3.0.8 Pipeline**: Loads Base64-encoded PDFs via `Loader.loadPDF`, merges them with `PDFMergerUtility`, stamps diagonal translucent watermarks and bottom-right Bates numbers using `PDType1Font(Standard14Fonts.FontName.HELVETICA_BOLD)`.
   - **DAG Validation**: Topologically validates optional pipeline step graphs using Kahn's algorithm; unknown dependencies, duplicate IDs, self-loops, or cycles fail fast with `400 Bad Request`.
   - **Cryptographic Receipts**: Computes `SHA-256` and `HmacSHA256` over output bytes and verifies receipts with constant-time `MessageDigest.isEqual`.
   - **Per-Tenant Degraded Mode**: Isolated per `tenantId` in a concurrent set; when enabled for a tenant, executes a deterministic metadata-only fallback without affecting other tenants.
   - **Immutable Usage Accounting**: Tracks `jobsExecuted`, `pagesProcessed`, and `jobsDeleted` per tenant against configured quotas; deleting jobs never rolls back historical execution counts.
   - **Event Emission**: Emits `com.signet.r43.batch_watermarking_bates_merge_engine.v1` on completion, seal, and deletion.

3. **Layer 3 — Fail-Closed API (`BatchWatermarkBatesController`)**
   - Base path: `/api/v2/rj_stirling_pdf/batch-watermarking-bates-merge-engine`
   - Exclusively delegates authentication and RBAC to `PlatformAuthGuard` (`requireWrite`, `requireRead`, `requireAdmin`) and converts `PlatformAuthException` via `authGuard.toErrorResponse(...)`. Raw identity or role headers are ignored.

4. **Layer 4 — Contracts, UI & Verification**
   - Schema: `core/batch/batch_watermarking_bates_merge_engine_schema.json`
   - Adapter: `core/batch/batch_watermarking_bates_merge_engine_adapter.yaml`
   - UI Panel: `frontend/src/editor/core/features/batch1/BatchWatermarkBatesPanel.tsx`
   - Production Test Suite: `BatchWatermarkBatesProductionTest`

## Durable batch downloads

Apply `V43_05_1__persist_rj_stirling_pdf_f05_batch_artifacts.sql` after the
initial F05 migration. With a JDBC data source, the batch record, initial audit
and artifact bytes commit in a single transaction. Downloads are tenant-scoped
and verify the persisted receipt before sending bytes. Configure the same
receipt signing key (`stirling.batchops.hmac-secret`) on all replicas. Deleting the job also deletes its artifact.
This migration cannot recover bytes from jobs created before artifact persistence.
