# Standing Engineering Governance & 4-Layer Verification Standard

All pull requests targeting `main` in `rj-Stirling-PDF` MUST satisfy [`docs/engineering/verification.md`](../docs/engineering/verification.md):

1. **4-Layer Production Completion**: Normalized SQL migration + JDBC repository, standard cryptography (`HMAC-SHA256`, `SHA-256`, `AES-256-GCM`), fail-closed `PlatformAuthGuard` RBAC routing, and accessible React/TypeScript UI + positive/negative tests.
2. **Master Tracker Safety**: Always reference `Part of #5 (...)` or `Part of #6 (...)`; never auto-close master roadmap issues.
3. **Required CI Checks**: Both `rj-Stirling-PDF Policy` and `rj-Stirling-PDF Verification Gate` MUST pass on the latest commit SHA with zero skipped or failing tests.
