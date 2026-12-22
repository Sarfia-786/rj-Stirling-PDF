#!/usr/bin/env node
/**
 * Fail-closed PR evidence, diff policy, and JSON test-report validator for rj-Stirling-PDF.
 * Usage: node scripts/ci/verify-pr-evidence.mjs [--pr-body <file>] [--diff <file>] [--test-report <file>]
 */
import fs from "node:fs";
import process from "node:process";

const MASTER_TRACKER_ISSUES = ["5", "6"];

export function validatePrBody(body) {
  const errors = [];
  if (!body || !body.trim()) {
    errors.push("PR body is empty.");
    return errors;
  }

  const requiredSections = [
    "## Acceptance Evidence",
    "## Negative-Case / Before-Fix Proof",
    "## Exact Verification Commands & Observed Outputs",
    "## Verification Checklist",
  ];
  for (const section of requiredSections) {
    if (!body.includes(section)) {
      errors.push(`Missing required PR section: ${section}`);
    }
  }

  const uncheckedMatches = body.match(/^\s*-\s*\[\s\]\s+.+$/gm);
  if (uncheckedMatches && uncheckedMatches.length > 0) {
    errors.push(`Found ${uncheckedMatches.length} unchecked checklist item(s) in PR body.`);
  }

  const autoCloseRegex = new RegExp(
    `\\b(?:close|closes|closed|fix|fixes|fixed|resolve|resolves|resolved)\\s+#(?:${MASTER_TRACKER_ISSUES.join("|")})\\b`,
    "i"
  );
  if (autoCloseRegex.test(body)) {
    errors.push("PR body auto-closes a master tracker issue (#5/#6); use 'Part of #<tracker>' instead.");
  }

  const negativeIdx = body.indexOf("## Negative-Case / Before-Fix Proof");
  if (negativeIdx >= 0) {
    const nextHeaderIdx = body.indexOf("\n## ", negativeIdx + 1);
    const negativeSection = body
      .slice(negativeIdx + "## Negative-Case / Before-Fix Proof".length, nextHeaderIdx >= 0 ? nextHeaderIdx : undefined)
      .replace(/<!--[\s\S]*?-->/g, "")
      .trim();
    if (negativeSection.length < 20) {
      errors.push("Negative-Case / Before-Fix Proof section must contain concrete verification evidence.");
    }
  }

  return errors;
}

export function validateDiff(diffText) {
  const errors = [];
  if (!diffText) {
    return errors;
  }

  let currentFile = "";
  const lines = diffText.split(/\r?\n/);
  for (const line of lines) {
    if (line.startsWith("+++ b/")) {
      currentFile = line.slice(6).trim();
      continue;
    }
    if (!line.startsWith("+") || line.startsWith("+++")) {
      continue;
    }
    const added = line.slice(1);
    const isValidatorSelf = currentFile.startsWith("scripts/ci/verify-pr-evidence");
    const isDocsOrTest =
      currentFile.startsWith("docs/") ||
      currentFile.endsWith(".md") ||
      currentFile.includes("/test/") ||
      currentFile.includes(".test.");

    if (isValidatorSelf) {
      continue;
    }

    if (!currentFile.endsWith(".md") && /\b(?:it|test|describe)\.(?:skip|only)\s*\(|@Disabled\b/.test(added)) {
      errors.push(`Hidden/skipped test directive in ${currentFile}: ${added.trim()}`);
    }

    if (
      currentFile.startsWith(".github/workflows/") &&
      currentFile.includes("verification-gate") &&
      /continue-on-error\s*:\s*true/i.test(added)
    ) {
      errors.push(`Disallowed continue-on-error: true in required workflow ${currentFile}`);
    }

    if (!isDocsOrTest && /\b(?:TODO|FIXME)\b/.test(added)) {
      errors.push(`Unresolved TODO/FIXME in added source line (${currentFile}): ${added.trim()}`);
    }

    if (
      !isDocsOrTest &&
      /(?:controller|api|route)/i.test(currentFile) &&
      /(?:x-actor-roles|x-actor-permissions|X-Principal-Roles|X-Principal-Id|x-actor-id)/i.test(added)
    ) {
      errors.push(`Spoofable raw identity/role header referenced in API handler (${currentFile}): ${added.trim()}`);
    }

    if (!isDocsOrTest && /\b(?:fnv1a|FNV-1a|MessageDigest\.getInstance\(\s*"MD5"\s*\))/i.test(added)) {
      errors.push(`Non-cryptographic placeholder hash (FNV-1a/MD5) in ${currentFile}: ${added.trim()}`);
    }
  }

  return errors;
}

export function validateTestReport(report) {
  const errors = [];
  if (!report || typeof report !== "object") {
    errors.push("Test report is missing or not valid JSON object.");
    return errors;
  }

  const total = Number(report.total ?? report.numTotalTests ?? 0);
  const passed = Number(report.passed ?? report.numPassedTests ?? 0);
  const failed = Number(report.failed ?? report.numFailedTests ?? 0);
  const skipped = Number(report.skipped ?? report.numPendingTests ?? 0);

  if (!Number.isFinite(total) || total <= 0) {
    errors.push(`Test report must contain > 0 tests (observed total=${total}).`);
  }
  if (!Number.isFinite(failed) || failed > 0) {
    errors.push(`Test report has failing tests (failed=${failed}).`);
  }
  if (!Number.isFinite(skipped) || skipped > 0) {
    errors.push(`Test report has skipped tests (skipped=${skipped}).`);
  }
  if (passed !== total) {
    errors.push(`Test report passed count (${passed}) does not equal total (${total}).`);
  }

  return errors;
}

function runCli(argv) {
  let prBodyPath = null;
  let diffPath = null;
  let testReportPath = null;

  for (let i = 0; i < argv.length; i++) {
    if (argv[i] === "--pr-body" && argv[i + 1]) {
      prBodyPath = argv[++i];
    } else if (argv[i] === "--diff" && argv[i + 1]) {
      diffPath = argv[++i];
    } else if (argv[i] === "--test-report" && argv[i + 1]) {
      testReportPath = argv[++i];
    }
  }

  if (!prBodyPath && !diffPath && !testReportPath) {
    console.error("Usage: node scripts/ci/verify-pr-evidence.mjs [--pr-body <file>] [--diff <file>] [--test-report <file>]");
    process.exit(2);
  }

  const allErrors = [];
  if (prBodyPath) {
    const body = fs.existsSync(prBodyPath) ? fs.readFileSync(prBodyPath, "utf8") : "";
    allErrors.push(...validatePrBody(body));
  }
  if (diffPath) {
    const diff = fs.existsSync(diffPath) ? fs.readFileSync(diffPath, "utf8") : "";
    allErrors.push(...validateDiff(diff));
  }
  if (testReportPath) {
    if (!fs.existsSync(testReportPath)) {
      allErrors.push(`Test report file not found: ${testReportPath}`);
    } else {
      try {
        const parsed = JSON.parse(fs.readFileSync(testReportPath, "utf8"));
        allErrors.push(...validateTestReport(parsed));
      } catch (err) {
        allErrors.push(`Failed to parse test report JSON: ${err.message}`);
      }
    }
  }

  if (allErrors.length > 0) {
    console.error("PR_EVIDENCE_FAILED:");
    for (const err of allErrors) {
      console.error(`  - ${err}`);
    }
    process.exit(1);
  }

  console.log("PR_EVIDENCE_PASSED");
}

if (import.meta.url === `file://${process.argv[1]}`) {
  runCli(process.argv.slice(2));
}
