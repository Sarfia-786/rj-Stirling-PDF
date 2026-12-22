# R43-F07: Zero-Knowledge RAM-Only Processing

- **API Base Path**: `/api/v2/rj_stirling_pdf/zero-knowledge-ram-only-processing`
- **Event Type**: `com.signet.r43.zero_knowledge_ram_only_processing.v1`
- **Primary Table**: `rj_stirling_pdf_core_f07_state_f07` (audit chain: `rj_stirling_pdf_core_f07_audit_f07`)
- **RAM-Only Cryptography**: Ephemeral 256-bit AES-GCM encryption with 96-bit `SecureRandom` IV and tenant-bound AAD, followed by deterministic `finally`-block byte zeroization of plaintext, key material, and ciphertext buffers.
- **Webhook & Circuit Breaker**: CloudEvents 1.0 delivery metadata with idempotency-key deduplication, exponential jitter backoff, and per-`(tenantId, webhookTarget)` circuit-breaker isolation.
- **Isolation & Safety**: Fail-closed `PlatformAuthGuard`, per-tenant degraded-mode local queueing, optimistic locking (`version`), and cascading delete without resurrection.
