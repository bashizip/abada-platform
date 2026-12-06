#!/usr/bin/env bash
# M7 C2 checks on kind, after kind-smoke.sh (engine image built from the branch):
#   - the migration Job of the install completed and the engine started with
#     migration off (it waited for the Job instead of migrating itself);
#   - the engine writes nothing outside /tmp (no /app/logs, no /app/data);
#   - a deleted engine pod drains: it logs the shutdown drain and the lease
#     release, and its replacement becomes ready;
#   - helm upgrade runs a new migration Job and the engine rolls out again.
# Full pod-kill with work in flight and rolling-upgrade scenarios are C3.
set -euo pipefail

ns="${ABADA_NAMESPACE:-abada}"
release="${ABADA_RELEASE:-abada}"
base="${ABADA_BASE_URL:-http://abada.localhost}"

# The ingress needs a moment to route to a pod that just became ready.
ready_through_ingress() {
  local n=0
  until curl -fsS "$base/api/actuator/health/readiness" >/dev/null; do
    n=$((n + 1)); [ "$n" -ge 30 ] && return 1; sleep 2
  done
}

job_complete() {
  kubectl -n "$ns" wait --for=condition=complete "job/$1" --timeout=600s
}

echo "Migration Job of revision 1 completed"
job_complete "${release}-migrate-1"
# Logs are read into a variable first: with pipefail, grep -q closing the pipe
# early would fail the pipeline even on a match.
job_logs="$(kubectl -n "$ns" logs "job/${release}-migrate-1" --tail=200)"
grep -qi "Successfully applied" <<<"$job_logs" \
  || { echo "$job_logs" | tail -20; echo "migration Job did not apply the migrations"; exit 1; }

echo "The engine ran with migration off"
pod="$(kubectl -n "$ns" get pods -l app.kubernetes.io/component=engine -o jsonpath='{.items[0].metadata.name}')"
env_vars="$(kubectl -n "$ns" get pod "$pod" -o jsonpath='{range .spec.containers[0].env[*]}{.name}={.value}{"\n"}{end}')"
grep -qx "ABADA_MIGRATE_ON_START=false" <<<"$env_vars"
engine_logs="$(kubectl -n "$ns" logs "$pod")"
grep -q "schema_migration_wait" <<<"$engine_logs" \
  || { echo "engine did not wait for the migration Job"; exit 1; }
if grep -q "Successfully applied" <<<"$engine_logs"; then
  echo "the engine migrated the schema itself"; exit 1
fi

echo "Only /tmp is writable in the engine pod"
volumes="$(kubectl -n "$ns" get pod "$pod" -o jsonpath='{range .spec.containers[0].volumeMounts[*]}{.mountPath}{"\n"}{end}' | grep -v serviceaccount || true)"
echo "$volumes"
[ "$volumes" = "/tmp" ] || { echo "unexpected writable mounts"; exit 1; }
if kubectl -n "$ns" exec "$pod" -- sh -c 'touch /app/probe' 2>/dev/null; then
  echo "the root filesystem is writable"; exit 1
fi

echo "A deleted engine pod drains and releases its leases"
kubectl -n "$ns" logs -f "$pod" > /tmp/engine-shutdown.log 2>&1 &
follower=$!
kubectl -n "$ns" delete pod "$pod" --wait=true --timeout=120s
sleep 2; kill "$follower" 2>/dev/null || true
grep -E "shutdown_drain (work_finished|timeout)" /tmp/engine-shutdown.log \
  || { tail -50 /tmp/engine-shutdown.log; echo "no shutdown drain in the stopped pod's log"; exit 1; }
grep -q "shutdown_drain released=" /tmp/engine-shutdown.log \
  || { echo "no lease release in the stopped pod's log"; exit 1; }
kubectl -n "$ns" rollout status deployment/"${release}-engine" --timeout=600s
ready_through_ingress

echo "helm upgrade runs a new migration Job and rolls the engine"
helm upgrade "$release" charts/abada -n "$ns" --reuse-values \
  --set-string engine.podAnnotations.c2-upgrade="$(date +%s)" --wait --timeout 15m
job_complete "${release}-migrate-2"
kubectl -n "$ns" rollout status deployment/"${release}-engine" --timeout=600s
ready_through_ingress

echo "kind C2 checks passed"
