# Kubernetes (Helm chart)

Status: **implemented, not certified** (M7 C1). The chart is checked in CI
(lint, schema, kubeconform, install on kind). The Kubernetes release gate (C3)
and the GKE Autopilot reference cluster (C8) certify it; until then the
certified topology remains Docker Compose (see
[deployment support](../reference/deployment-support.md)).

The chart in [`charts/abada`](../../charts/abada) installs the same release
images, migrations and API as the Compose distribution. It does not replace
it: the Compose stack, the release bundle and the installer are unchanged.

## What the chart installs

| Component | Objects |
| --- | --- |
| Engine | Deployment, Service, HorizontalPodAutoscaler (CPU, optional pending-work metric), PodDisruptionBudget (`minAvailable: 1` when more than one replica), topology spread across zones and nodes |
| Studio | Deployment, Service, ConfigMap with `/config.js` (API URL, OIDC URL, realm and client), PodDisruptionBudget |
| Agent worker | Deployment, optional HorizontalPodAutoscaler |
| Routing | Ingress (class configurable, TLS from cert-manager or an existing Secret) or Gateway API `HTTPRoute`; Studio at `/`, the engine at `/api` on one host |
| Isolation | NetworkPolicy per component; a ServiceAccount per component with token automount off |
| Files (optional) | RustFS StatefulSet for clusters without an object store |

Every pod runs as a non-root user with a read-only root filesystem, no
privilege escalation, all capabilities dropped and `seccompProfile:
RuntimeDefault`. Scratch directories are `emptyDir` volumes.

## Requirements

- Kubernetes 1.29 or newer, Helm 3.
- PostgreSQL 15 or newer, reachable from the cluster (self-run, Cloud SQL,
  RDS). The chart never installs a production database.
- An OIDC provider. Studio signs in with a Keycloak-compatible client
  (`<url>/realms/<realm>`); other providers are M7 C6.
- An S3-compatible object store, or `rustfs.enabled: true`.
- An ingress controller or a Gateway API implementation.

## Secrets

Every credential comes from a Secret you create; values never hold one. The
values schema rejects a password, a secret key or a provider key written in
values, a password in the JDBC URL and a credential-like `extraEnv` entry with
a plain `value`.

| Value | Secret keys (defaults) | Used by |
| --- | --- | --- |
| `database.existingSecret` | `password` (and `usernameKey` if set) | Engine |
| `files.existingSecret` | `access-key`, `secret-key` | Engine |
| `rustfs.existingSecret` | `access-key`, `secret-key`, `sse-master-key` | RustFS |
| `ai.encryptionKey.existingSecret` | `encryption-key` (`openssl rand -base64 32`) | Engine: encrypts provider keys saved in Studio; all replicas share it |
| `ai.existingSecret` | any `ABADA_LLM_*` variable, loaded as environment | Engine: provider keys served to the worker |
| `agentWorker.auth.existingSecret` | `client-secret` (mode `oidc`) or `token` (mode `token`) | Agent worker |
| `oidc.keycloakAdmin.existingSecret` | `client-secret` | Engine: user administration in Studio |

```bash
kubectl create namespace abada
kubectl -n abada create secret generic abada-database --from-literal=password='…'
kubectl -n abada create secret generic abada-files \
  --from-literal=access-key='…' --from-literal=secret-key='…' \
  --from-literal=sse-master-key="$(openssl rand -base64 32)"
kubectl -n abada create secret generic abada-encryption \
  --from-literal=encryption-key="$(openssl rand -base64 32)"
kubectl -n abada create secret generic abada-agent-worker --from-literal=client-secret='…'
```

Keep the RustFS `sse-master-key` and the `encryption-key` with your backups:
files and saved provider keys cannot be read without them.

## Install

Start from the profile that matches the cluster and override what differs:

| Profile | Database | Files | Routing |
| --- | --- | --- | --- |
| `values-onprem.yaml` | external PostgreSQL | in-cluster RustFS | ingress-nginx, cert-manager |
| `values-gke.yaml` | Cloud SQL (private IP) | Cloud Storage (S3 interoperability) | GKE Gateway (`HTTPRoute`) |
| `values-eks.yaml` | Amazon RDS | Amazon S3 | AWS Load Balancer Controller, ACM |
| `values-dev.yaml` | in-cluster PostgreSQL | in-cluster RustFS | ingress-nginx on kind; **never production** |

```bash
helm install abada oci://ghcr.io/abadaplatform/charts/abada --version 1.3.0 \
  -n abada -f values-onprem.yaml \
  --set host=abada.example.com \
  --set database.url='jdbc:postgresql://db.example.internal:5432/abada_engine?sslmode=require' \
  --set oidc.issuerUri=https://auth.example.com/realms/abada
```

The OIDC provider needs the `abada-frontend` public client with
`https://<host>/*` as redirect URI and `https://<host>` as web origin, the
`groups` claim and the `abada-frontend` audience, and a confidential
`abada-agent-worker` client with a service account in the `abada-worker`
group, as in the Compose production identity guide.

## Network policy

With `networkPolicy.enabled` (the default):

- The engine accepts traffic on 5601 only from Studio, the agent worker and
  the peers in `networkPolicy.ingressFrom` (the ingress controller's
  namespace by default; load-balancer ranges on GKE and EKS).
- With `networkPolicy.egress.restrict` (the default), the engine may reach DNS,
  PostgreSQL, the object store, the OIDC issuer and model / MCP endpoints, and
  nothing else; the worker may reach DNS, the engine, the OIDC issuer and model
  endpoints; Studio and RustFS have no egress.
- Each destination is a port list plus NetworkPolicy peers. An empty peer list
  allows that port to any address; set `ipBlock` ranges (for example the
  Cloud SQL or RDS subnet) to narrow it.

## Configuration notes

- **Same origin.** Studio calls the engine at `https://<host>/api`, so the
  browser needs no CORS; `ABADA_ALLOWED_ORIGINS` is set to the public origin.
- **Studio configuration** is rendered into a ConfigMap mounted as
  `/config.js`; changing it rolls the Studio pods. No image rebuild.
- **Schema migrations.** Until M7 C2 the engine runs Flyway when it
  starts. Migration as a Helm hook Job, graceful lease release on SIGTERM and
  scheduler safety with N replicas are M7 C2.
- **Logs** go to stdout. The 1.2 engine image also writes a log file under
  `/app/logs`, which is an `emptyDir` here.
- **Autoscaling.** The engine HPA scales on CPU; `engine.autoscaling.pendingWork`
  adds a Pods metric served by a metrics adapter (for example
  prometheus-adapter).
- **Images** come from `global.imageRegistry` (`ghcr.io/abadaplatform`), tag
  `global.imageTag` or the chart's `appVersion`.

## Validate a change to the chart

```bash
charts/abada/ci/schema-tests.sh          # lint, render, schema rejections, kubeconform
python3 charts/abada/ci/generate-schema.py   # after a change to values.yaml
```

The `Helm chart` workflow runs these checks and installs `values-dev.yaml` on
kind (`charts/abada/ci/kind-smoke.sh`): Studio and `/config.js` through the
ingress, engine readiness, a Keycloak sign-in as alice and authenticated API
calls.

## Publication

Each `v*` release tag packages the chart and pushes it to
`oci://ghcr.io/<owner>/charts/abada`, after checking that `version` and
`appVersion` in `Chart.yaml` equal the release version.
