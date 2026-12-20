#!/usr/bin/env bash
set -euo pipefail

REPO="${1:-Sarfia-786/rj-Stirling-PDF}"
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"

echo "Installing branch protection ruleset on ${REPO}..."
gh api --method POST "repos/${REPO}/rulesets" --input "${SCRIPT_DIR}/main-rules.json"
echo "Verifying active rulesets on ${REPO}:"
gh api "repos/${REPO}/rulesets" --jq '.[] | {id, name, enforcement}'
