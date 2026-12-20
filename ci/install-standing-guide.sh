#!/usr/bin/env bash
set -euo pipefail

REPO="${1:-Sarfia-786/rj-Stirling-PDF}"
TITLE="Standing Engineering Governance & 4-Layer Verification Standard"
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"

EXISTING="$(gh issue list --repo "${REPO}" --state open --search "${TITLE} in:title" --json number --jq '.[0].number // empty')"
if [ -n "${EXISTING}" ]; then
  gh issue edit "${EXISTING}" --repo "${REPO}" --body-file "${SCRIPT_DIR}/standing-guide-issue.md"
  echo "Updated standing governance issue #${EXISTING}."
else
  gh issue create --repo "${REPO}" --title "${TITLE}" --body-file "${SCRIPT_DIR}/standing-guide-issue.md"
fi
