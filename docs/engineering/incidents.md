# Engineering Incident & Root-Cause Catalog

This catalog documents concrete defects identified during the Phase 0 audit of `Sarfia-786/rj-Stirling-PDF` at commit `572defdf37f3d1c086075b14e6ce7973fa8d7472` and the permanent controls implemented to prevent recurrence.

## INC-001: Unsafe `pull_request_target` Triggers & Hardcoded Upstream Repo Checks
- **Symptom**: Five inherited workflows (`PR-Demo-cleanup.yml:4`, `auto-labelerV2.yml:3`, `check_toml.yml:6`, `pr-conflict-labeler.yml:4`, `pr-size-limit.yml:8`) trigger on `pull_request_target`, and `check_toml.yml:23` hardcodes `Stirling-Tools/Stirling-PDF` / `Frooodle/Stirling-PDF`.
- **Why Missed Earlier**: Upstream template workflows were copied verbatim without a repository-scoped verification gate.
- **Permanent Control**: Introduced `.github/workflows/rj-stirling-pdf-verification-gate.yml` using `pull_request` + `push` + `workflow_dispatch` with least-privilege `contents: read`, commit-SHA-pinned actions, and `step-security/harden-runner`.

## INC-002: Silent CI Failures via `continue-on-error: true`
- **Symptom**: Required build and test workflows (`backend-build.yml:83,93,146`, `frontend-validation.yml:51,56,107`, `ai-engine.yml:59,65,126`, `check-generated-models.yml:95,102,154`, `coverage-aggregate.yml:86,210,220`, `db-migration-test.yml:127`) contained `continue-on-error: true`, allowing failing lint or test steps to report green.
- **Why Missed Earlier**: No automated workflow diff validator existed to fail closed on `continue-on-error: true`.
- **Permanent Control**: `scripts/ci/verify-pr-evidence.mjs` fails closed whenever `continue-on-error: true` appears in added required workflow lines, and `.github/workflows/rj-stirling-pdf-verification-gate.yml` has zero `continue-on-error: true` steps.

## INC-003: Spoofable Raw Identity & Role Headers in v2 API Prototypes
- **Symptom**: Early v2 prototypes extracted tenant identity and roles directly from untrusted HTTP headers (`X-Tenant-Id`, `X-Principal-Id`, `X-Principal-Roles`) without cryptographic credential verification.
- **Why Missed Earlier**: No centralized server-side auth guard or diff policy blocked raw header trust in v2 controllers.
- **Permanent Control**: Implemented `stirling.software.SPDF.platform.auth.PlatformAuthGuard` + `PlatformTokenCodec` (HMAC-SHA256 Bearer tokens, SHA-256 API keys, signed session cookies, constant-time signature checks, `Cache-Control: no-store`) and enforced a diff ban on raw identity/role header trust in `scripts/ci/verify-pr-evidence.mjs`.

## INC-004: Incomplete Vertical Delivery (Missing Persistent Schema or UI Layer)
- **Symptom**: Backend-only prototypes shipped without normalized SQL migrations or accessible React/TypeScript frontend panels.
- **Why Missed Earlier**: PR template lacked a 4-layer Acceptance Evidence table and automated JSON test-report gate.
- **Permanent Control**: Updated `.github/pull_request_template.md`, `CONTRIBUTING.md`, `AGENTS.md`, and `scripts/ci/verify-pr-evidence.mjs` to mandate all 4 vertical layers plus zero-failure, zero-skip JSON test reports.
