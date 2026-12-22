# Automated Controls & Host-Side Governance Inventory

## In-Repo Automated Controls

| Control | Path | Purpose |
| :--- | :--- | :--- |
| Two-Job Verification Gate | `.github/workflows/rj-stirling-pdf-verification-gate.yml` | Runs `rj-Stirling-PDF Policy` and `rj-Stirling-PDF Verification Gate` on `pull_request`, `push` (`main`), and `workflow_dispatch` with SHA-pinned actions and zero `continue-on-error: true`. |
| Fail-Closed PR & Test Validator | `scripts/ci/verify-pr-evidence.mjs` | Validates PR evidence sections, master-tracker `Part of #5/#6` compliance, diff bans (skipped tests, TODO/FIXME, spoofable auth headers, FNV-1a/MD5 crypto, `continue-on-error: true`), and non-empty 0-failure 0-skip JSON test reports. |
| Validator Unit Tests | `scripts/ci/verify-pr-evidence.test.mjs` | Positive and negative tests proving every policy rule passes valid inputs and fails closed on violations. |
| Centralized Auth & RBAC Guard | `app/core/src/main/java/stirling/software/SPDF/platform/auth/PlatformAuthGuard.java` | Enforces HMAC-SHA256 Bearer / SHA-256 API key / signed cookie authentication, strict tenant matching, non-empty role RBAC, and `Cache-Control: no-store` JSON errors. |
| Auth Guard Regression Suite | `app/core/src/test/java/stirling/software/SPDF/platform/auth/PlatformAuthGuardTest.java` | Proves `401`, `403 TENANT_MISMATCH`, `403 TENANT_HEADER_MISMATCH`, `403 FORBIDDEN_ROLE`, and valid `200` flows. |
| Code Ownership | `CODEOWNERS` and `.github/CODEOWNERS` | Protects `.github/workflows/`, `scripts/ci/`, `ci/`, `docs/engineering/`, `app/core/src/main/java/stirling/software/SPDF/platform/auth/`, `AGENTS.md`, and `CONTRIBUTING.md`. |
| PR Evidence Template | `.github/pull_request_template.md` | Enforces Acceptance Evidence table, negative-case proof, and 8-item verification checklist. |

## Host-Side Governance Activation (Repository Admin)

```bash
# Install branch protection ruleset requiring both CI jobs on main
bash ci/protect-main.sh Sarfia-786/rj-Stirling-PDF

# Create or update and pin the standing governance issue
bash ci/install-standing-guide.sh Sarfia-786/rj-Stirling-PDF
```
