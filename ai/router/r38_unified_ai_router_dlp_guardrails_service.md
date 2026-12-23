# R38 Unified AI Router & DLP Guardrails (`R43-F10`)

## Overview
Implements the `contracts.ai.router.openai.v1` Pareto cost-latency-quality routing engine and pre-flight DLP guardrails for Stirling PDF (`com.signet.r43.r38_unified_ai_router_dlp_guardrails.v1`).

## Security & Authentication
- Every endpoint under `/api/v2/rj_stirling_pdf/r38-unified-ai-router-dlp-guardrails` authenticates strictly via `PlatformAuthGuard` (`requireRead`, `requireWrite`, `requireAdmin`).
- Raw identity or role headers (`X-Actor-*`, `X-User-*`, `X-Roles`) are never read or trusted.
- Tenant isolation is enforced on every read, state update, delete, stream, usage, and degraded-mode operation; cross-tenant access and `X-Tenant-Id` mismatches fail closed with HTTP `403`.

## Core Capabilities
1. **Pareto Cost-Latency-Quality Router**: Filters candidates against caller bounds (`maxCostUsd`, `maxLatencyMs`, `minQualityScore`), eliminates Pareto-dominated candidates, and deterministically selects the optimal frontier model.
2. **Pre-Flight DLP Guardrails**: Scans prompts for AWS access keys (`AKIA...`), PEM private keys, US SSNs, Luhn-valid payment cards, and email addresses.
   - `BLOCK` mode persists a `DLP_BLOCKED` trace with audit checksum and HMAC receipt and rejects with HTTP `422`.
   - `REDACT` mode scrubs sensitive spans (`[REDACTED:<CATEGORY>]`) prior to routing.
3. **Cryptographic Integrity**: Maintains a `SHA-256` audit transition hash chain (`rj_stirling_pdf_ai_routing_audit_f10`) and signs each routing decision with an `HmacSHA256` receipt verified via constant-time `MessageDigest.isEqual`.
4. **Per-Tenant Degraded Mode (`[SES-2]`)**: Admin-controlled per-tenant degraded mode routes deterministically to `stirling-local-llama3-8b-q4` (`local-ses2`) without affecting other tenants.
5. **Reliability**: Composite `(tenant_id, idempotency_key)` uniqueness with payload SHA-256 conflict detection (`409`), optimistic locking on `version` (`409`), cascading deletes without resurrection, server-measured `latencyMs`, SSE streaming (`text/event-stream`), and immutable tenant usage accounting.

## Persistence
- Flyway migration: `V43_10__create_rj_stirling_pdf_ai_routing_traces_f10.sql`
- Tables: `rj_stirling_pdf_ai_routing_traces_f10`, `rj_stirling_pdf_ai_routing_audit_f10`
- Repository: `R38AiRouterRepository` (pure JDBC via `ObjectProvider<DataSource>` with automatic DDL init and thread-safe in-memory fallback for unit tests).
