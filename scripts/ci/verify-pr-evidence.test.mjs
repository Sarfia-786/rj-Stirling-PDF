import assert from "node:assert/strict";
import test from "node:test";
import { validateDiff, validatePrBody, validateTestReport } from "./verify-pr-evidence.mjs";

const VALID_PR_BODY = `
Part of #5 (R43-F01)

## Acceptance Evidence
| Layer | Status | Evidence |
| --- | --- | --- |
| All 4 | Pass | Verified |

## Negative-Case / Before-Fix Proof
Verified 401 UNAUTHENTICATED on spoofed headers, 403 TENANT_MISMATCH on cross-tenant access, and 409 Conflict on divergent idempotency payloads.

## Exact Verification Commands & Observed Outputs
spotlessCheck passed; 73/73 tests passed.

## Verification Checklist
- [x] Verified all 4 layers
- [x] Verified positive and negative tests
`;

test("valid PR body passes", () => {
  assert.deepEqual(validatePrBody(VALID_PR_BODY), []);
});

test("PR body auto-closing master tracker #5 or #6 fails closed", () => {
  const errors = validatePrBody(`${VALID_PR_BODY}\nCloses #5`);
  assert.ok(errors.some((e) => e.includes("master tracker")));
});

test("PR body with unchecked checklist item fails closed", () => {
  const errors = validatePrBody(`${VALID_PR_BODY}\n- [ ] Pending check`);
  assert.ok(errors.some((e) => e.includes("unchecked")));
});

test("PR body missing negative-case proof fails closed", () => {
  const bad = VALID_PR_BODY.replace(
    "Verified 401 UNAUTHENTICATED on spoofed headers, 403 TENANT_MISMATCH on cross-tenant access, and 409 Conflict on divergent idempotency payloads.",
    ""
  );
  const errors = validatePrBody(bad);
  assert.ok(errors.some((e) => e.includes("Negative-Case")));
});

test("diff blocks skipped tests, TODOs, spoofable headers, FNV-1a/MD5, and continue-on-error", () => {
  const badDiff = [
    "+++ b/app/core/src/test/java/SampleTest.java",
    "+@Disabled",
    "+++ b/app/core/src/main/java/stirling/software/SPDF/api/MyController.java",
    "+String roles = request.getHeader(\"x-actor-permissions\");",
    "+// TODO: wire real auth later",
    "+MessageDigest.getInstance(\"MD5\");",
    "+++ b/.github/workflows/rj-stirling-pdf-verification-gate.yml",
    "+        continue-on-error: true",
  ].join("\n");

  const errors = validateDiff(badDiff);
  assert.equal(errors.length, 5);
});

test("clean production diff passes", () => {
  const goodDiff = [
    "+++ b/app/core/src/main/java/stirling/software/SPDF/platform/auth/PlatformAuthGuard.java",
    "+Mac mac = Mac.getInstance(\"HmacSHA256\");",
  ].join("\n");
  assert.deepEqual(validateDiff(goodDiff), []);
});

test("test report validator passes non-empty 100% pass report and fails empty/failed/skipped", () => {
  assert.deepEqual(validateTestReport({ total: 12, passed: 12, failed: 0, skipped: 0 }), []);
  assert.ok(validateTestReport({ total: 0, passed: 0, failed: 0, skipped: 0 }).length > 0);
  assert.ok(validateTestReport({ total: 10, passed: 9, failed: 1, skipped: 0 }).length > 0);
  assert.ok(validateTestReport({ total: 10, passed: 9, failed: 0, skipped: 1 }).length > 0);
});
