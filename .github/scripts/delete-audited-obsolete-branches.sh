#!/usr/bin/env bash
set -euo pipefail

: "${GH_TOKEN:?GH_TOKEN is required}"
: "${GH_REPO:?GH_REPO is required}"

# Audited on 2026-12-29:
# - branches whose pull requests were merged and are now superseded by main;
# - closed, unmerged proposals rejected because they are obsolete, incompatible,
#   or violate the standalone-plugin boundary;
# - one branch already fully behind main.
# Never delete main, and never delete a branch that currently backs an open PR.
branches=(
  "audit/poka-yoke-production-hardening"
  "ci/paper-server-smoke-test"
  "ci/pull-request-validation"
  "dependabot/github_actions/softprops/action-gh-release-3.0.5"
  "dependabot/maven/io.papermc.paper-paper-api-26.3.build.273-stable"
  "dependabot/maven/net.kyori-adventure-text-minimessage-5.2.0"
  "dependabot/maven/net.kyori-adventure-text-serializer-legacy-5.2.0"
  "docs/pre-production-readiness"
  "docs/release-pipeline-and-recovery-clarity"
  "fix/audit-thread-mailbox-vault"
  "fix/ci-node24-source-economy"
  "fix/final-compatibility-ci-guard"
  "fix/isolate-sqlite-driver"
  "hardening/async-player-access"
  "hardening/money-input-validation"
  "hardening/unit-tests-and-mailbox-review"
  "maintenance/phase1-dependency-refresh"
  "perf/market-read-batching"
  "production/ci-single-release-pipeline"
  "production/phase1-command-ownership-audit"
  "production/phase1-reconciled"
  "production/phase2-economic-integrity"
  "production/phase3-persistence-migrations"
  "production/phase4-compatibility-integrations"
  "production/phase5-stress-staging"
  "production/phase6-documentation-release-engineering"
  "production/phase7-release-certification"
  "production/sql-operational-certification"
  "qa/universal-production-assurance"
  "work/block2-bazaar-index"
  "work/phase1-p0"
  "release/v1.0.2-main-cleanup"
)

open_prs="$(gh pr list --repo "$GH_REPO" --state open --json headRefName --limit 1000)"
failures=0

for branch in "${branches[@]}"; do
  if jq -e --arg branch "$branch" 'any(.[]; .headRefName == $branch)' <<< "$open_prs" >/dev/null; then
    echo "::error::Refusing to delete $branch because it backs an open pull request."
    failures=1
    continue
  fi

  encoded="$(jq -rn --arg value "$branch" '$value | @uri')"
  error_file="$(mktemp)"
  if gh api "repos/$GH_REPO/branches/$encoded" >/dev/null 2>"$error_file"; then
    if gh api --method DELETE "repos/$GH_REPO/git/refs/heads/$encoded" >/dev/null 2>"$error_file"; then
      echo "Deleted obsolete branch: $branch"
    else
      cat "$error_file" >&2
      echo "::error::Could not delete $branch."
      failures=1
    fi
  elif grep -Eq 'HTTP 404|Not Found' "$error_file"; then
    echo "Already absent: $branch"
  else
    cat "$error_file" >&2
    echo "::error::Could not inspect $branch."
    failures=1
  fi
  rm -f "$error_file"
done

if (( failures != 0 )); then
  echo "::error::Some audited branches could not be safely removed."
  exit 1
fi

remaining="$(gh api --paginate "repos/$GH_REPO/branches?per_page=100" --jq '.[].name' | grep -vx 'main' || true)"
if [[ -n "$remaining" ]]; then
  echo "::error::Branches remain outside main; they were not in the audited allowlist:"
  printf '%s\n' "$remaining"
  exit 1
fi

echo "Branch consolidation complete: main is the only remaining branch."
