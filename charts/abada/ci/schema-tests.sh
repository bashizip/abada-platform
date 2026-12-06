#!/usr/bin/env bash
# Chart acceptance checks that need no cluster (M7 C1):
#   - helm lint --strict and helm template pass for every values profile;
#   - the schema rejects a missing issuer, a missing database Secret and a
#     plain-text password in values;
#   - kubeconform validates the rendered manifests (when installed).
# Run from the repository root: charts/abada/ci/schema-tests.sh
set -euo pipefail

chart="$(cd "$(dirname "$0")/.." && pwd)"
out="$(mktemp -d)"
trap 'rm -rf "$out"' EXIT
failures=0

pass() { printf 'ok   %s\n' "$1"; }
fail() { printf 'FAIL %s\n' "$1"; failures=$((failures + 1)); }

for profile in values-dev.yaml values-onprem.yaml values-gke.yaml values-eks.yaml; do
  if helm lint --strict "$chart" -f "$chart/$profile" >"$out/lint.log" 2>&1; then
    pass "lint $profile"
  else
    cat "$out/lint.log"; fail "lint $profile"
  fi
  if helm template abada "$chart" -f "$chart/$profile" >"$out/${profile%.yaml}.rendered.yaml" 2>"$out/template.log"; then
    pass "template $profile"
  else
    cat "$out/template.log"; fail "template $profile"
  fi
done

# Each case must be rejected at install time, with the given message.
reject() {
  local name="$1" expected="$2"; shift 2
  if helm template abada "$chart" -f "$chart/values-onprem.yaml" "$@" >"$out/reject.log" 2>&1; then
    fail "schema rejects $name (rendered without error)"
  elif grep -q -- "$expected" "$out/reject.log"; then
    pass "schema rejects $name"
  else
    cat "$out/reject.log"; fail "schema rejects $name (unexpected error)"
  fi
}

reject "a missing issuer" "/oidc/issuerUri" --set oidc.issuerUri=
reject "a missing database Secret" "/database/existingSecret" --set database.existingSecret=
reject "a plain-text database password" "additional properties 'password' not allowed" --set database.password=s3cret
reject "a password in the JDBC URL" "/database/url" --set 'database.url=jdbc:postgresql://db:5432/abada?password=s3cret'
reject "a plain-text files secret key" "additional properties 'secretKey' not allowed" --set files.secretKey=s3cret
reject "a provider key in engine.env" "invalid propertyName 'ABADA_LLM_OPENAI_API_KEY'" --set engine.env.ABADA_LLM_OPENAI_API_KEY=sk-test
reject "a plain-text secret in extraEnv" "/engine/extraEnv/0" \
  --set 'engine.extraEnv[0].name=ABADA_LLM_API_KEY' --set 'engine.extraEnv[0].value=sk-test'
reject "an unknown key" "additional properties 'replica' not allowed" --set engine.replica=3
reject "a missing object store" "files.endpoint is required" --set rustfs.enabled=false
reject "a grace period shorter than the shutdown (C2)" "terminationGracePeriodSeconds must be at least" \
  --set engine.terminationGracePeriodSeconds=30

# M7 C2: the migration Job is a pre-install/pre-upgrade hook, except with the
# chart's own development PostgreSQL; the engine pods then never migrate.
if helm template abada "$chart" -f "$chart/values-onprem.yaml" >"$out/c2.yaml" 2>&1 \
  && grep -q "helm.sh/hook: pre-install,pre-upgrade" "$out/c2.yaml" \
  && grep -A1 "name: ABADA_MIGRATE_ON_START" "$out/c2.yaml" | grep -q '"false"'; then
  pass "migration Job is a hook and engine pods do not migrate"
else
  fail "migration Job is a hook and engine pods do not migrate"
fi
if helm template abada "$chart" -f "$chart/values-dev.yaml" >"$out/c2dev.yaml" 2>&1 \
  && grep -q "name: abada-migrate-1" "$out/c2dev.yaml" && ! grep -q "helm.sh/hook" "$out/c2dev.yaml"; then
  pass "with the development PostgreSQL the migration Job is an ordinary resource"
else
  fail "with the development PostgreSQL the migration Job is an ordinary resource"
fi
if helm template abada "$chart" -f "$chart/values-onprem.yaml" --set engine.migration.job.enabled=false >"$out/c2off.yaml" 2>&1 \
  && ! grep -q "kind: Job" "$out/c2off.yaml" \
  && grep -A1 "name: ABADA_MIGRATE_ON_START" "$out/c2off.yaml" | grep -q '"true"'; then
  pass "without the Job the engine pods migrate on start"
else
  fail "without the Job the engine pods migrate on start"
fi

# A credential-like name taken from a Secret is accepted.
if helm template abada "$chart" -f "$chart/values-onprem.yaml" \
  --set 'engine.extraEnv[0].name=ABADA_LLM_API_KEY' \
  --set 'engine.extraEnv[0].valueFrom.secretKeyRef.name=abada-ai' \
  --set 'engine.extraEnv[0].valueFrom.secretKeyRef.key=key' >/dev/null 2>"$out/accept.log"; then
  pass "schema accepts a credential from a Secret in extraEnv"
else
  cat "$out/accept.log"; fail "schema accepts a credential from a Secret in extraEnv"
fi

if command -v kubeconform >/dev/null 2>&1; then
  for rendered in "$out"/*.rendered.yaml; do
    if kubeconform -strict -summary -kubernetes-version "${KUBE_VERSION:-1.29.0}" \
      -schema-location default \
      -schema-location 'https://raw.githubusercontent.com/datreeio/CRDs-catalog/main/{{.Group}}/{{.ResourceKind}}_{{.ResourceAPIVersion}}.json' \
      "$rendered"; then
      pass "kubeconform $(basename "$rendered")"
    else
      fail "kubeconform $(basename "$rendered")"
    fi
  done
else
  echo "skip kubeconform (not installed)"
fi

if [ "$failures" -ne 0 ]; then
  echo "$failures check(s) failed"
  exit 1
fi
echo "all chart checks passed"
