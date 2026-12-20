# R43-F03: Visual Drag-and-Drop Pipeline Builder Service

## Architecture Overview

Feature R43-F03 provides a multi-tenant, conflict-free DAG pipeline builder for Stirling-PDF Core:

- **Layer 1 (Persistence)**: Flyway migration `V43_03__create_rj_stirling_pdf_core_f03_state_f03.sql` defines `rj_stirling_pdf_core_f03_state_f03` and `rj_stirling_pdf_core_f03_audit_f03`. `VisualBuilderRepository` executes parameterized JDBC queries via `ObjectProvider<DataSource>` with automatic DDL bootstrapping and a thread-safe in-memory JDBC mirror when no `DataSource` bean is registered.
- **Layer 2 (Domain Service)**: `VisualBuilderService` enforces:
  - Lamport-clock delta ordering with deterministic `deltaId` tie-breaking.
  - Full DAG acyclicity validation (Kahn's topological sort plus endpoint and self-loop validation).
  - Deterministic canonical snapshot compaction with `SHA-256` payload hashing, `HmacSHA256` chained audit checksums, and constant-time `MessageDigest.isEqual` verification.
  - Per-tenant degraded mode (`ConcurrentHashMap.newKeySet()` keyed by `tenantId`) with a sub-45ms deterministic fallback snapshot.
  - Idempotent pipeline creation (`(tenant_id, idempotency_key)` uniqueness with `409` on divergent payloads), optimistic version locking (`409` on stale `expectedVersion`), cascading delete without resurrection (`404` on subsequent GET), immutable usage accounting, and `com.signet.r43.visual_drag_and_drop_pipeline_builder.v1` SSE event emission.
- **Layer 3 (Fail-Closed API)**: `VisualBuilderController` serves `/api/v2/rj_stirling_pdf/visual-drag-and-drop-pipeline-builder` and authenticates every request exclusively through `PlatformAuthGuard` (`requireRead`, `requireWrite`, `requireAdmin`).
- **Layer 4 (Contract, UI & Verification)**: JSON Schema, YAML adapter contract, accessible React/TypeScript panel (`VisualPipelineBuilderPanel.tsx`), and JUnit 5 production verification suite (`VisualBuilderProductionTest.java`).
