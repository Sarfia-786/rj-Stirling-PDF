# Contributing to `rj-Stirling-PDF`

All human and AI-agent contributions MUST adhere to the 4-layer production standard documented in [`docs/engineering/verification.md`](docs/engineering/verification.md).

## Mandatory Requirements

1. **4-Layer Vertical Completion**: Every feature MUST ship with normalized SQL migrations + JDBC persistence, real standard cryptography (`HMAC-SHA256`, `SHA-256`, `AES-256-GCM`) and tenant-isolated domain logic, fail-closed `PlatformAuthGuard` API routing, and accessible React/TypeScript UI + positive/negative tests.
2. **Master Tracker Safety**: Never use `Closes #5`, `Fixes #5`, `Closes #6`, or `Fixes #6`. Always reference `Part of #5 (<FEATURE_IDs>)` or `Part of #6 (<FEATURE_IDs>)`.
3. **Zero Silent Failures**: Never add `@Disabled`, `it.skip`, `test.skip`, `continue-on-error: true`, unresolved `TODO`/`FIXME`, spoofable identity/role headers, or FNV-1a/MD5 placeholder cryptography.
4. **Verification Gate**: Run `spotlessCheck`, `node --test scripts/ci/verify-pr-evidence.test.mjs`, Gradle core/proprietary builds, JUnit 5 suites, and `node scripts/ci/verify-pr-evidence.mjs --test-report <report.json>` before opening a PR. Keep incomplete PRs in **Draft**.
