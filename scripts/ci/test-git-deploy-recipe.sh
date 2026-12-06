#!/usr/bin/env bash
# End-to-end check of the G2 CI recipe (scripts/ci/abada-git-deploy.sh) against a running engine.
# Builds a throwaway Git repository, deploys from it commit after commit and checks what the engine recorded.
#
# Environment: ABADA_URL (engine API base, e.g. http://localhost:5601/api) and either ABADA_TOKEN or
# ABADA_HEADERS (trusted-proxy identity of a deployer). Requires bash, curl, jq and git.
set -euo pipefail

recipe="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/abada-git-deploy.sh"
api="${ABADA_URL:?ABADA_URL is required}"
api="${api%/}"
default_project="00000000-0000-0000-0000-000000000001"
export ABADA_SOURCE_REPOSITORY="https://git.example.com/acme/recipe-check"
# The recipe must read the commit from the checkout, not from the CI job running this check.
unset GITHUB_SHA GITHUB_REF GITHUB_REPOSITORY CI_COMMIT_SHA CI_COMMIT_REF_NAME CI_PROJECT_URL

fail() { echo "recipe check FAILED: $*" >&2; exit 1; }
auth=()
[[ -n "${ABADA_TOKEN:-}" ]] && auth+=(-H "Authorization: Bearer ${ABADA_TOKEN}")
if [[ -n "${ABADA_HEADERS:-}" ]]; then
  while IFS= read -r header; do [[ -n "$header" ]] && auth+=(-H "$header"); done <<< "$ABADA_HEADERS"
fi
get() { curl --silent --show-error --fail "${auth[@]}" "$api$1"; }

repo="$(mktemp -d)"
trap 'rm -rf "$repo"' EXIT
cd "$repo"
git init -q -b main
commit() { git -c user.name="Recipe Check" -c user.email=recipe@example.invalid commit -q "$@"; }
key="recipe_check_$(date +%s)_$$"
mkdir processes
write_process() {
  cat > processes/check.apl.yaml <<EOF
version: abada.io/v1
metadata:
  name: ${key}
flow:
  entry: start
  nodes:
    - id: start
      type: webhook
      next: work
    - id: work
      type: engine-task
      service: $1
      next: end
    - id: end
      type: end
EOF
}

versions() { get "/v1/projects/${default_project}/processes/${key}/versions"; }

echo "1. a first commit deploys v1 with its SHA"
write_process "abada:recipe-one"
git add . && commit -m one
first="$(git rev-parse HEAD)"
"$recipe" deploy
[[ "$(versions | jq -r '.[0].version')" == "1" ]] || fail "v1 was not deployed"
[[ "$(versions | jq -r '.[0].source.commit')" == "$first" ]] || fail "v1 does not carry commit $first"
[[ "$(versions | jq -r '.[0].source.ref')" == "refs/heads/main" ]] || fail "v1 does not carry the ref"
[[ "$(versions | jq -r '.[0].source.repository')" == "$ABADA_SOURCE_REPOSITORY" ]] || fail "v1 does not carry the repository"

echo "2. a commit that does not change the process keeps v1 and its SHA"
commit --allow-empty -m unrelated
"$recipe" deploy
[[ "$(versions | jq 'length')" == "1" ]] || fail "an unchanged process made a new version"
[[ "$(versions | jq -r '.[0].source.commit')" == "$first" ]] || fail "v1 lost its commit"

echo "3. a changed process deploys v2 with the new SHA"
write_process "abada:recipe-two"
commit -am two
second="$(git rev-parse HEAD)"
"$recipe" deploy
[[ "$(versions | jq -r '.[0].version')" == "2" ]] || fail "v2 was not deployed"
[[ "$(versions | jq -r '.[0].source.commit')" == "$second" ]] || fail "v2 does not carry commit $second"

echo "4. an invalid file stops the whole deployment"
write_process "abada:recipe-three"
printf 'version: abada.io/v1\nmetadata:\n  name: %s_broken\nflow:\n  entry: nowhere\n  nodes: []\n' "$key" \
  > processes/broken.apl.yaml
git add . && commit -m broken
if "$recipe" deploy; then fail "an invalid file was accepted"; fi
[[ "$(versions | jq 'length')" == "2" ]] || fail "a valid file was deployed next to an invalid one"

echo "5. the deployment audit names the commit"
get "/v1/admin/audit?action=process.deploy&limit=50" \
  | jq -e --arg commit "$second" '[.items[] | select(.details.sourceCommit == $commit)] | length >= 1' >/dev/null \
  || fail "no admin audit event carries commit $second"

echo "recipe check passed"
