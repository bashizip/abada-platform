#!/usr/bin/env bash
# Validate and deploy APL processes from a Git checkout, recording the commit on each new version (G2).
#
# Usage:
#   abada-git-deploy.sh validate [FILE...]   validate every file, deploy nothing
#   abada-git-deploy.sh deploy   [FILE...]   validate every file, then deploy them in order
#
# With no FILE, every tracked *.apl.yaml file of the checkout is used, in path order.
# Nothing is deployed unless every file is valid. Abada never contacts the Git server:
# this script sends the commit SHA, ref and repository URL that the CI job knows.
#
# Environment:
#   ABADA_URL                 engine API base URL, including /api (required), e.g. https://abada.example.com/api
#   ABADA_TOKEN               OIDC access token with the process:deploy scope (or the deployer role)
#   ABADA_HEADERS             extra request headers, one "Name: value" per line (for a trusted-proxy engine)
#   ABADA_SOURCE_COMMIT       commit SHA; defaults to GITHUB_SHA, CI_COMMIT_SHA or `git rev-parse HEAD`
#   ABADA_SOURCE_REF          ref; defaults to GITHUB_REF, CI_COMMIT_REF_NAME or the current branch
#   ABADA_SOURCE_REPOSITORY   repository URL without credentials; defaults to the GitHub or GitLab project URL
#
# Requires bash, curl, jq and git. Exit status: 0 success, 1 invalid file or refused deployment, 2 usage or setup error.
set -euo pipefail

die() { echo "abada-git-deploy: $*" >&2; exit 2; }

mode="${1:-}"
case "$mode" in
  validate|deploy) shift ;;
  *) die "usage: $0 validate|deploy [FILE...]" ;;
esac

[[ -n "${ABADA_URL:-}" ]] || die "ABADA_URL is required (the engine API base URL, e.g. https://abada.example.com/api)"
for tool in curl jq git; do
  command -v "$tool" >/dev/null 2>&1 || die "$tool is required"
done
api="${ABADA_URL%/}"

commit="${ABADA_SOURCE_COMMIT:-${GITHUB_SHA:-${CI_COMMIT_SHA:-}}}"
[[ -n "$commit" ]] || commit="$(git rev-parse HEAD 2>/dev/null || true)"
ref="${ABADA_SOURCE_REF:-${GITHUB_REF:-${CI_COMMIT_REF_NAME:-}}}"
[[ -n "$ref" ]] || ref="$(git symbolic-ref -q HEAD 2>/dev/null || true)"
repository="${ABADA_SOURCE_REPOSITORY:-}"
if [[ -z "$repository" && -n "${GITHUB_REPOSITORY:-}" ]]; then
  repository="${GITHUB_SERVER_URL:-https://github.com}/${GITHUB_REPOSITORY}"
elif [[ -z "$repository" && -n "${CI_PROJECT_URL:-}" ]]; then
  repository="$CI_PROJECT_URL"
fi

files=("$@")
if [[ ${#files[@]} -eq 0 ]]; then
  mapfile -t files < <(git ls-files -- '*.apl.yaml' | LC_ALL=C sort)
fi
[[ ${#files[@]} -gt 0 ]] || die "no *.apl.yaml file to $mode"

curl_args=(--silent --show-error --connect-timeout 10 --max-time 120)
[[ -n "${ABADA_TOKEN:-}" ]] && curl_args+=(-H "Authorization: Bearer ${ABADA_TOKEN}")
if [[ -n "${ABADA_HEADERS:-}" ]]; then
  while IFS= read -r header; do
    [[ -n "$header" ]] && curl_args+=(-H "$header")
  done <<< "$ABADA_HEADERS"
fi

workdir="$(mktemp -d)"
trap 'rm -rf "$workdir"' EXIT

# Prints the HTTP status; the body goes to $workdir/body.
call() {
  curl "${curl_args[@]}" -o "$workdir/body" -w '%{http_code}' "$@" || echo "000"
}

invalid=0
for file in "${files[@]}"; do
  [[ -f "$file" ]] || die "$file: no such file"
  jq -Rs '{source: .}' < "$file" > "$workdir/request.json"
  status="$(call -X POST -H 'Content-Type: application/json' --data-binary "@$workdir/request.json" \
    "$api/v1/apl/validate")"
  if [[ "$status" != "200" ]]; then
    echo "::error file=$file::validation request failed with HTTP $status: $(head -c 500 "$workdir/body")" >&2
    exit 2
  fi
  if [[ "$(jq -r '.valid' "$workdir/body")" == "true" ]]; then
    echo "valid    $file ($(jq -r '.processKey' "$workdir/body"))"
  else
    invalid=1
    echo "invalid  $file" >&2
    jq -r --arg file "$file" '.issues[] | select(.severity == "ERROR")
      | "::error file=\($file)::\(.code) \(.path // .elementId // "") \(.message)"' "$workdir/body" >&2
  fi
done

if [[ $invalid -ne 0 ]]; then
  echo "abada-git-deploy: nothing deployed, fix the invalid files first" >&2
  exit 1
fi
[[ "$mode" == "validate" ]] && exit 0

[[ -n "$commit" ]] || die "no commit SHA: set ABADA_SOURCE_COMMIT"
source_args=(-F "sourceCommit=$commit")
[[ -n "$ref" ]] && source_args+=(-F "sourceRef=$ref")
[[ -n "$repository" ]] && source_args+=(-F "sourceRepository=$repository")

for file in "${files[@]}"; do
  status="$(call -X POST -F "file=@$file;filename=$(basename "$file")" "${source_args[@]}" \
    -H "Idempotency-Key: git-${commit}-$(printf '%s' "$file" | sha256sum | cut -c1-16)" \
    "$api/v1/processes/deploy")"
  if [[ "$status" != "200" ]]; then
    echo "::error file=$file::deployment refused with HTTP $status: $(head -c 1000 "$workdir/body")" >&2
    exit 1
  fi
  jq -r --arg file "$file" --arg commit "$commit" '"deployed \($file) as \(.processDefinitionId) v\(.version)"
    + (if (.source.commit // "") == ($commit | ascii_downcase) then " from \(.source.commit[0:12])"
       else " (unchanged since commit \((.source.commit // "unknown")[0:12]))" end)' "$workdir/body"
done
