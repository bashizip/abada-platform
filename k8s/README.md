# Kubernetes

The raw manifests that lived in `k8s/base` are replaced by the Helm chart in
[`charts/abada`](../charts/abada) (M7 C1). The chart installs the engine,
Studio and the agent worker with production defaults: external PostgreSQL and
OIDC, credentials from existing Secrets, NetworkPolicy, non-root pods with a
read-only root filesystem, autoscaling and disruption budgets.

See [docs/operations/kubernetes.md](../docs/operations/kubernetes.md).
