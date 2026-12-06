#!/usr/bin/env bash
# Smoke test of a values-dev.yaml install on kind, through the ingress:
# Studio and its runtime configuration, engine readiness, a Keycloak sign-in
# as alice and authenticated API calls with her token (M7 C1 acceptance).
set -euo pipefail

base="${ABADA_BASE_URL:-http://abada.localhost}"
ns="${ABADA_NAMESPACE:-abada}"

retry() {
  local n=0
  until "$@"; do
    n=$((n + 1))
    if [ "$n" -ge 30 ]; then return 1; fi
    sleep 5
  done
}

echo "Studio health"
retry curl -fsS "$base/health" >/dev/null

echo "Studio runtime configuration"
config="$(curl -fsS "$base/config.js")"
echo "$config"
grep -q "apiUrl: \"$base/api\"" <<<"$config"
grep -q "oidcUrl: \"$base/auth\"" <<<"$config"

echo "Studio index"
curl -fsS "$base/" | grep -q 'config.js'

echo "Engine readiness"
retry curl -fsS "$base/api/actuator/health/readiness" >/dev/null

echo "Sign in as alice (abada-frontend, issuer $base/auth/realms/abada-dev)"
token="$(retry curl -fsS -X POST "$base/auth/realms/abada-dev/protocol/openid-connect/token" \
  -d grant_type=password -d client_id=abada-frontend -d username=alice -d password=alice \
  | python3 -c 'import json,sys; print(json.load(sys.stdin)["access_token"])')"

echo "Authenticated API calls"
curl -fsS -H "Authorization: Bearer $token" "$base/api/v1/projects" >/dev/null
status="$(curl -fsS -H "Authorization: Bearer $token" "$base/api/v1/admin/status")"
echo "admin status: $status"
grep -q '"configured":true' <<<"$status"

echo "Anonymous API call is rejected"
code="$(curl -s -o /dev/null -w '%{http_code}' "$base/api/v1/projects")"
[ "$code" = "401" ] || { echo "expected 401, got $code"; exit 1; }

echo "Agent worker is running and not restarting"
sleep 30
kubectl -n "$ns" get pods -l app.kubernetes.io/component=agent-worker \
  -o jsonpath='{range .items[*]}{.status.phase} {.status.containerStatuses[0].restartCount}{"\n"}{end}' \
  | tee /dev/stderr | awk '$1 != "Running" || $2 != "0" { bad = 1 } END { exit bad }'

echo "Pods run as non-root with a read-only root filesystem"
kubectl -n "$ns" get deploy abada-engine abada-studio abada-agent-worker \
  -o jsonpath='{range .items[*]}{.metadata.name} {.spec.template.spec.securityContext.runAsNonRoot} {.spec.template.spec.containers[0].securityContext.readOnlyRootFilesystem}{"\n"}{end}' \
  | tee /dev/stderr | awk '$2 != "true" || $3 != "true" { bad = 1 } END { exit bad }'

echo "kind smoke test passed"
