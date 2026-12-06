# Abada roadmap — 1.0.0-rc.6 → 1.3.0

This is the only active roadmap. It replaces `roadmap-to-1.0.md`,
`roadmap-to-1.1.0-rc.md`, `abada-studio-execution-plan.md` and
`saas-roadmap.md`, which are kept for history in `docs/archive/`. Release publication gates in
`1.0-rc-publication-gates.md` still apply to every candidate.

Last reviewed: 2026-12-06. Horizon: 2026-09-28 → 2027-01-24. M1–M4 shipped early
(1.1.0 on 2026-10-14); M5 shipped as 1.2.0 (tagged 2026-11-12, published
2026-11-22). The public launch is no longer on 1.2.0: it waits for **1.3.0, the
launch release** (Git sync, Business Entities, Kubernetes; see below), planned
for 2027-01-24, with the launch from 2027-01-25. N1, the SDK track, G4, B5 and
M7 C4–C8 follow the launch. M8 (hosted Abada Cloud, 2.0.0) follows M7.

## 1.3.0 — the launch release

Decided on 2026-12-06: Git sync, Business Entities and Kubernetes are
critical, and Abada is not launched publicly without them. They ship together
in 1.3.0, and the public launch (r/java, Show HN, planned around FOSDEM
2027-01-30/31) follows it. Scope:

| Track | In 1.3.0 | After the launch |
| --- | --- | --- |
| Git sync (M6) | G1 export and import, G2 commit SHA on deploy and CI recipe, G3 Git-managed projects | G4 two-way sync and the VS Code extension |
| Business Entities | B1 Entity Types and graphical editor, B2 create and seal, B3 attach, B4 change requests | B5 compliance |
| Kubernetes (M7) | C1 Helm chart, C2 engine on Kubernetes, C3 Kubernetes gate in CI | C4–C8 |
| Other | — | N1 Office files, SDK track L1–L7, a Studio `/agents` list |

The three tracks run in parallel. G1 comes first in Git sync because G2 and
the export of Entity Types (B1) build on it; Kubernetes depends on neither.
G2 and B2 both add a Flyway migration: the first one merged takes `V45`.

| Week (2026–2027) | Git sync | Business Entities | Kubernetes |
| --- | --- | --- | --- |
| 12-07 → 12-13 | G1 | B1 engine side (`ENTITY_TYPE`, validation) | C1 |
| 12-14 → 12-20 | G2 | B2 seal, hash chain, signature | C2 |
| 12-21 → 12-27 | — | B2 read and verify API | C3 |
| 12-28 → 01-03 | G3 | B1 graphical editor in Studio | — |
| 01-04 → 01-10 | G3 | B3 | — |
| 01-11 → 01-17 | — | B4 | 1.3.0-rc.1 and gate report |
| 01-18 → 01-24 | — | — | fixes, documentation, release notes, 1.3.0 published |

Release candidates (`1.3.0-rc.N`) go through the usual publication gates
without public announcement. If a track slips, the launch date moves, not the
scope.

## Product definition

Abada is the governed runtime for AI-driven business processes:
**agents advise, rules decide, humans approve, PostgreSQL remembers.**

- APL (YAML) is the primary language. BPMN is an import and compatibility boundary.
- A model call never runs inside a workflow transaction. Its result enters
  process state only through an engine command that validates it.
- Every AI decision leaves evidence an auditor can read later. Every
  AI-proposed change to a process is backed by replay evidence and approved by
  people under a review policy. Nothing auto-applies.
- Self-hosted, AGPL-3.0 (worker SDK Apache-2.0), PostgreSQL as the only required infrastructure up to 1.1; from 1.2, self-hosted installations also require RustFS (self-hosted S3-compatible object storage) for process files.
- Two distributions of one product (from M7). **Self-hosted** (Docker Compose
  and the installer, RustFS, your OIDC provider) stays the default and is not
  changed by cloud work. **Kubernetes / cloud-native** (a Helm chart, on
  premises or in a public cloud) runs the same images, the same engine and the
  same migrations, and may use managed PostgreSQL, S3 or GCP Cloud Storage and
  an external secret store. No feature exists in one distribution only.
- From M8, a hosted service, **Abada Cloud** (multi-tenant SaaS operated by
  us), runs the same engine. Self-hosted installations keep working as a
  single implicit tenant with no visible change.

Target users: regulated and sovereignty-sensitive organisations (banks,
telcos, public sector) that must run on their own infrastructure.

## Milestones

| Milestone | Dates | Release | Exit demo |
| --- | --- | --- | --- |
| M1 Truth and safety | 09-28 → 10-16 | 1.0.0-rc.6 | Malicious expression rejected at deploy; invalid or low-confidence agent output routes to a human; 4 slow agent tasks, no duplicate model call; site claims match the code |
| M2 Real process shapes | 10-19 → 11-06 | 1.1.0-rc.1 | Rework loop (agent drafts → human rejects with comment → agent revises → approve) survives an engine kill mid-loop |
| M3 Agents that act | 11-09 → 11-27 | 1.1.0-rc.2 | Agent uses MCP read tools, proposes an approval-required write, human approves; a crash does not repeat the write; cost per instance visible; a triage agent delegates a sub-case to a governed child process, the parent resumes with its result and the lineage is visible |
| M4 Governed improvement | 11-30 → 12-18 | 1.1.0 | Override-rate finding → proposal replayed on the last 20 real cases → approved from the replay diff; one-click rollback |
| M5 Studio experience | 10-19 → 11-12 (published 11-22) | 1.2.0 | Open a finished instance and tell at a glance which path it took and why; start an instance and watch it run step by step at a calm pace with the audit trail writing itself; an engine task fails, the node shows the incident and a Retry in place, the retry plays out on screen; a human fills a sectioned form with a file upload; a decision table is edited in the properties panel; an NL prompt is refined in the workspace and applied; the admin audit shows who changed what |
| M7 Cloud and Kubernetes native | after 1.2.0 | 1.3.0 (C1–C3), after the launch (C4–C8) | The same release images are installed with Compose on a VM and with the Helm chart on kind and on GKE Autopilot; the same end-to-end test passes on all three; an engine pod is killed mid-agent-task and another pod finishes the work with no duplicate model call; the Compose stack and the installer needed no change |
| M8 Abada Cloud (SaaS) | after M7 | 2.0.0 | Two organisations sign up self-service, choose a plan and a region, deploy a process and run an agent; the isolation suite proves neither can see the other's definitions, instances, tasks, files, workers, audit or usage through the API, a worker, Studio or a webhook; usage is metered and an invoice issued; one organisation exports everything and the export runs unchanged on a self-hosted 2.0.0 install |

## M1 — Truth and safety

Full specifications: [`m1-task-specs.md`](m1-task-specs.md).

- [x] T1 CEL replaces Nashorn for conditions and decision tables; scripts opt-in in a class-filtered sandbox; delegate allow-list
- [x] T2 Loud expression failures (typed rollback, deploy-time checks)
- [x] T3 Agent worker concurrency and lock heartbeat
- [x] T4 Engine-side agent output contract (JSON Schema, confidence, single result variable)
- [x] T5 `on_low_confidence` / `on_invalid_output` routing
- [x] T6 Default-deny agent inputs; nested paths; data out of the system prompt
- [x] T7 `on_error` routing for agent and engine-task
- [x] T8 O(V+E) cycle detection
- [x] T9 Remove or label drifted fields
- [x] T10 Token usage in attempt metadata
- [x] T11 Truth in the repository (AGENTS.md, README, roadmap consolidation)
- [x] T12 Truth on the web (site claims corrected; the outdated PDF brief was removed and will be replaced later)
- [x] rc.6 gate report and exit demo — [report](1.0-rc.6-gate-report-2026-09-23.md): exit demo passed (heartbeat race found and fixed); GO signed off and published 2026-09-23
- [x] 1.0.0-rc.8 — fix release on top of rc.7: agent worker startup retry after host reboots; AI provider keys saved in Studio serve agent tasks, Insight and authoring (several providers, Flyway `V22` `ai_providers`, worker credentials endpoint, `ABADA_ENCRYPTION_KEY` generated and enforced); agent error details with stack traces in Studio; Studio undo/redo — [report](1.0-rc.8-gate-report-2026-10-01.md); published 2026-10-01
- [x] 1.0.0-rc.7 — Studio and packaging follow-up to M1, no engine or schema change: BPMN-notation canvas with ELK layout and four canvas fixes, bundled fonts (no Google Fonts), dev login theme, `LICENSE` in the archive and images, single-VM server profile — [report](1.0-rc.7-gate-report-2026-09-28.md); published 2026-09-28

## M2 — Real process shapes

Full specifications: [`m2-task-specs.md`](m2-task-specs.md) (added as tasks start).

- [x] E1 One APL contract: `GET /v1/apl/schema`, `POST /v1/apl/validate`; Studio types generated from the schema; Studio parser reduced to YAML ↔ canvas mapping; typed `metadata.variables` with unknown-identifier warnings (deferred from T2) — [spec](m2-task-specs.md#e1--one-apl-contract--done)
- [x] E2 Token entity: Flyway `V23` `process_tokens` table (id, instance, activity, scope, parent, loop counter, state); migrate active tokens and join bookkeeping; joins count token ids; upgrade tests from V1–V22 schemas; waiting work names its token; fixes dropped same-command join arrivals — [spec](m2-task-specs.md#e2--token-entity--done)
- [x] E3 Bounded loops: back-edges allowed only with `max_iterations`; `on_exhausted` route or incident (V24 `incidents`); BPMN cycles bounded too and loop/multi-instance markers rejected — [spec](m2-task-specs.md#e3--bounded-loops--done)
- [x] E4 Boundaries: `on_error`, `on_timeout` as real boundary events on agent, engine-task and human-input; enforced `sla_hours` with escalation; migrate M1 synthetic outcome gateways; agent `fallback_models`, rate-limit deferral and operator retry on another allowed model
- [x] E5 Human review primitive: `outcomes: [approve, reject]`, required reject comment written to a variable
- [x] E6 Studio: back-edges, boundary events, loop and timeout inspector
- [x] 1.1.0-rc.1 — M2 release candidate: E1–E6, Studio incident list and retry on another model, Dry Run kept across layout-only edits, end-to-end tutorial with screenshots; exit demo covered by `AplReviewRuntimeTest` on PostgreSQL (rejection with comment, engine stopped mid-loop, revised draft and approval after restart) — [report](1.1-rc.1-gate-report-2026-10-04.md)

## M3 — Agents that act

Full specifications: [`m3-task-specs.md`](m3-task-specs.md).

- [x] E7 Tool registry: `TOOL_SERVER` project resources (MCP), per-tool policy read / write / approval-required, deploy-time resolution
- [x] E8 Tool loop in the worker with `max_turns`, `max_tokens_total`, `budget_usd`
- [x] E9 Journaled steps: `POST /v1/external-tasks/{id}/steps`; resume after the last committed step; idempotency keys on write tools
- [x] E10 Approval-required tools suspend the agent and create a human task
- [x] E11 Evidence and cost: `agent_steps` with retention/redaction policy, encrypted at rest; per-model price table
- [x] E12 Studio: SSE from the outbox; agent-step inspector
- [x] E13 Routing agents: `routes:` validated by the engine
- [x] E20 Governed delegation: `call-process` node on the E2 token model (child linked by `parent_instance_id` / `parent_token_id`, typed inputs and outputs, `max_depth`); agents may declare `delegates:` and propose a delegation admitted only through an engine command (declared target, schema-checked inputs, optional `approval: required`); agent identity (id, prompt version, model) recorded on every step and delegation. Done when an engine kill mid-child neither duplicates nor orphans it and lineage shows in audit and Studio

Released as `1.1.0-rc.2` on 2026-10-10 ([gate report](1.1-rc.2-gate-report-2026-10-10.md)).

The engine never calls tool servers; MCP lives in the worker.

## M4 — Governed improvement and launch

Full specifications: [`m4-task-specs.md`](m4-task-specs.md). Released as `1.1.0` on
2026-10-14 ([gate report](1.1-gate-report-2026-10-14.md), signed off).

- [x] E14 Override-rate, confidence-drift, calibration and cost signals (`reviewed_by` link from agent to human node)
- [x] E15 Replay before approval: in-memory replay on the last N cases, outcome diff, policy can require it (tools are not run; start inputs are recorded from this release)
- [x] E16 One-click rollback to a prior immutable version (second-approver option deferred)
- [x] E17 Schema-driven NL authoring with patch-mode refine
- [x] E21 Bounded for-each: `for_each` over a list variable with `max_items` and `max_parallel`, each item a governed child process, results gathered in order, a failed item does not fail the others
- [x] E18 Site: `/investors` page and a claims register checked by the build; demo-video script (the recording and the Astro migration are not done)
- [x] E19 1.1.0 gate report, upgrade notes, pilot runbook: [release notes](../release-notes/1.1.0-release-notes.md), [upgrade section](../operations/upgrading.md), [pilot runbook](../operations/pilot-runbook.md), [gate report](1.1-gate-report-2026-10-14.md); published 2026-10-14

## M5 — Studio experience

Full specifications: [`m5-task-specs.md`](m5-task-specs.md).

**Scope frozen on 2026-11-12.** 1.2.0 ships S1–S15 in full. It was tagged on
2026-11-12 and published on 2026-11-22, ahead of the planned 2026-12-04;
the public launch, first planned for December, waits for 1.3.0 (decided
2026-12-06). Nothing else enters 1.2.0. Later releases bring new features only, not items deferred from
this list, so the cut line below no longer applies to M5: a slip moves the
release date, not the scope.

Pacing is a
presentation concern: the engine keeps executing at full speed and the Studio
plays the event stream back at a human pace, always showing how far behind it is.

- [x] S1 Motion foundation and design tokens (shared durations/easings on `motion`, reduced-motion, no more repeated hex colours)
- [x] S2 The path taken, at a glance: engine records the flow each token took; on the diagram the path is dense, numbered and drawn on top, decisions show the matched branch, unreached nodes fade (hover to explore, toggle to show all)
- [x] S3 Paced playback of running instances and Dry Run (calm / brisk / instant, lag badge, *Jump to now*; incidents and terminal states never held back)
- [x] S4 Incident on the node: highlighted failing node, Retry / Retry on another model in a card anchored to it, the retry shown step by step
- [x] S5 Live audit trail open from the start of the instance, entries appearing one by one in sync with the canvas
- [x] S6 Operations redesign (design mock first; KPIs, live list, canvas-centred instance view, split of the 900-line files)
- [x] S7 Node properties and palette: every node kind fully editable in the properties panel (decision tables first: rules, reorder, rule-level engine validation), the palette drawn in the canvas shapes, the matched rule in Operations
- [x] S8 Form designer: compact controls whose density adapts to the form size; a large editor panel; sections, columns and steps; richer field types; validation and `visible_when` enforced by the engine
- [x] S9 File upload in human tasks: bytes in RustFS (self-hosted S3-compatible object storage, required for self-hosted installations, started by Compose and the installer), metadata in PostgreSQL (Flyway `V42`), references in variables, attach in the completion transaction, RBAC and audit
- [x] S10 Administration audit trail: append-only `admin_audit_events` (Flyway `V43`) written in the mutation's transaction, denied attempts included, no secrets; filterable table with live updates and CSV export
- [x] S11 Execution variables and JSON everywhere: same small font for keys and values, collapsible tree with search for many/nested variables, JSON view; one highlighted `JsonViewer` replaces every raw JSON block
- [x] S12 NL authoring workspace: pinnable/collapsible NL bar; on submit a large dialog to refine the draft with a live diagram, YAML and diff, then apply to the Studio as one undoable change
- [x] S13 Documentation: Studio version on every page, "New" sidebar badges driven by `since:` frontmatter, user-friendly release notes and a *What's new* entry
- [x] S14 User guide, screenshots, 1.2.0 release notes and gate report
- [x] S15 Files as agent input (multimodal): an agent node declares `files`; the agent worker downloads them through the engine with its lease and sends them to vision-capable models (images, PDF); file id and sha256 in the evidence, never the bytes; typed error when a model cannot read the type

## M6 — Git sync and agent files (after 1.2.0)

New features only (see the M5 scope freeze). Full specifications:
[`m6-task-specs.md`](m6-task-specs.md). Planned on 2026-11-12. Since
2026-12-06, G1–G3 ship in 1.3.0, the launch release (see above); N1 and G4
follow the launch. Git sync (G1–G4) added on 2026-11-25: opt-in and additive,
it changes nothing for projects that do not use it. Target: create a project
locally (for example in VS Code), import it into Studio, and keep the local
copy and a Studio hosted anywhere in sync through Git.

- [ ] N1 (after the launch) Office and text files as agent input: S15 extended beyond images and PDF. Text formats (CSV, TXT, JSON, Markdown) sent as text; Excel converted to structured text per sheet; Word converted to PDF or text; the conversion runs on the installation's own infrastructure, never at the model provider; the evidence keeps the sha256 of the original file and of the converted content; typed errors for an unsupported format or a conversion over its limits
- [ ] G1 Git sync, step 1 (opt-in): export a project as its Studio tree (`processes/*.apl.yaml`, `forms/*.json` from the Form Designer, `resources/`, `media/`, `agents/`, `tests/`) plus `abada.project.yaml`, and import it through the existing revisions; no secret exported; deterministic serialisation, byte-identical round trip; no schema change — [spec](m6-task-specs.md#g--git-sync-opt-in-additive)
- [ ] G2 Git sync, step 2: optional repository, ref and commit SHA recorded on each deployed definition version and shown in Studio and the audit; CI recipe for GitHub Actions and GitLab CI using `POST /v1/apl/validate`
- [ ] G3 Git sync, step 3: per-project Git-managed mode, off by default: pull from a linked branch (webhook or schedule), deploy with the SHA, that project read-only in Studio; E16 rollback kept with drift shown; any Git server, offline included
- [ ] G4 Git sync, step 4 (after the launch): two-way sync between a local project and Studio: commit from Studio to a branch and open a pull or merge request; a local authoring tool (for example a VS Code extension) on the same layout

## M7 — Cloud and Kubernetes native (after 1.2.0)

Full specifications: [`m7-task-specs.md`](m7-task-specs.md). Planned on
2026-11-13. Since 2026-12-06, C1–C3 ship in 1.3.0, the launch release (see
above); C4–C8 follow the launch.

Abada gains a second distribution, Kubernetes / cloud-native, next to the
self-hosted one. **Guardrails:** the Compose stack, the installer and RustFS
stay the default and are not modified for this milestone; cloud adapters are
opt-in and off by default; both distributions run the same images and
migrations; nothing new contacts us; the Compose release gate keeps running
unchanged next to the new Kubernetes gate.

- [ ] C1 Helm chart (`charts/abada`, OCI on ghcr): engine, Studio and agent worker; autoscaling and disruption budgets; Ingress or Gateway API; NetworkPolicy; non-root and read-only root filesystem; `existingSecret` for every credential; external PostgreSQL and OIDC required; RustFS or an S3-compatible endpoint for files; values profiles for on-premises, GKE and EKS; replaces `k8s/base`
- [ ] C2 Engine on Kubernetes: leases released and in-flight commands finished on SIGTERM; Flyway run by a Helm pre-install/pre-upgrade Job, engine pods validate only; no dependency on local `/app/data`; every `@Scheduled` job proven safe with N replicas (model discovery and price catalog included); Studio runtime configuration from environment
- [ ] C3 Kubernetes gate in CI: chart lint and schema check, install on kind, the release end-to-end test against it, pod-kill and rolling-upgrade scenarios with no duplicate state transition
- [ ] C4 Cloud object stores: AWS S3 and GCP Cloud Storage behind the existing `ObjectStore` interface, with server-side encryption and workload identity; RustFS stays the default and the only store in Compose
- [ ] C5 Managed PostgreSQL: Cloud SQL and Amazon RDS certified; lease acquisition (`SKIP LOCKED`, advisory locks) tested behind PgBouncer in transaction mode or the limitation documented; optional IAM database authentication
- [ ] C6 Identity and secrets: OIDC certified with Microsoft Entra ID, Amazon Cognito and Google Identity Platform (Keycloak stays the reference); External Secrets Operator supported; no secret in chart values
- [ ] C7 Observability on Kubernetes: ServiceMonitor for the Prometheus Operator, OTLP to a cluster collector, the bundled dashboards packaged as an optional ConfigMap
- [ ] C8 Supply chain and certification: cosign-signed images and chart, SBOM per image, a GKE Autopilot reference cluster passing the C3 gate, new rows in the deployment support matrix, upgrade guide from Compose to Kubernetes (PostgreSQL and object-store migration) and 1.3.0 release notes

## M8 — Abada Cloud: hosted SaaS (2.0.0, after M7)

Full specifications: [`m8-task-specs.md`](m8-task-specs.md). Planned on
2026-11-13; dates are set when M7 ships. A major release: tenancy changes the
schema, the API and the worker protocol, and the service needs pricing,
billing and operations that do not exist yet. Depends on M7 (the chart, the
cloud object stores and managed PostgreSQL are its foundation).

**Guardrails:** one engine and one AGPL codebase for every distribution; no
governance or runtime capability exists only in the hosted service; a
self-hosted installation runs as one implicit tenant and its operators see no
change; tenant isolation is enforced in the database, not only in code; a
tenant can always leave with all of its data and run it self-hosted.

- [ ] P1 Tenancy model decision record: pooled tier (shared database, `tenant_id` and PostgreSQL row-level security) and dedicated tier (one M7 Helm release per tenant); what each plan gets; decided and recorded before any code
- [ ] P2 Tenant in the engine: `tenant_id` on every tenant-owned table (Flyway, fresh and upgrade paths, self-hosted rows backfilled to the default tenant); row-level security policies; tenant context from the JWT and the worker credential; every query, lease, scheduler, timer and outbox row scoped
- [ ] P3 Isolation beyond the database: files under a per-tenant prefix with a per-tenant encryption key; worker credentials and the external worker protocol scoped per tenant; model providers, MCP servers and secrets per tenant; webhooks, caches, metrics labels and logs tenant-aware; fair work acquisition and rate limits against noisy neighbours
- [ ] P4 Control plane (`abada-cloud`): sign-up, organisations, plans, provisioning of pooled and dedicated tenants, suspension, deletion with a verified purge; operator console
- [ ] P5 Identity: hosted accounts with MFA for small teams; per-tenant SSO federation (OIDC, then SAML) for organisations that bring their own IdP; invitations and roles per tenant
- [ ] P6 Metering and quotas: usage events written through the transactional outbox (instances started, agent calls, tokens and model spend, storage, seats); quotas and spend caps enforced by the engine; usage visible to the tenant in Studio
- [ ] P7 Pricing and billing: plans and prices decided (free tier, team, business, enterprise/dedicated); billing provider with card and African payment rails (mobile money); invoices, VAT, trials, dunning, plan changes
- [ ] P8 Models in the hosted service: bring-your-own provider key per tenant, or Abada-managed models billed by metered spend; per-tenant spend caps; the evidence record unchanged
- [ ] P9 Regions and data residency: at least one EU and one African region at launch, a tenant pinned to its region, backups kept in-region, residency stated in the contract
- [ ] P10 Portability: export a tenant (definitions, versions, instances and history, audit, files, configuration without secrets) and import it into a self-hosted install; tested on every release
- [ ] P11 Operations: SLOs and the SLA per plan, status page, on-call and incident process, per-tenant backup and point-in-time restore, a disaster-recovery exercise before launch
- [ ] P12 Security, compliance and legal: external penetration test focused on tenant isolation; SOC 2 Type I / ISO 27001 readiness plan; terms of service, DPA, privacy policy and sub-processor list; licence position for the control plane and contributions (CLA or DCO) settled with counsel
- [ ] P13 Launch: pricing page and sign-up on the site, hosted-service documentation, migration guide self-hosted ⇄ cloud, 2.0.0 release notes and gate report

## Track — SDKs in more languages (after the 1.3.0 launch)

Full specifications: [`sdk-task-specs.md`](sdk-task-specs.md). Added and
decided on 2026-11-22. Since 2026-12-06, L1 and L2 start after the 1.3.0
launch release; their dates are set then. L3–L7 follow in that order; the release each one
ships in is set when L2 has shipped.

Teams that adopt Abada already write their workers, their AI agents and the
applications that start processes in Python, C#, TypeScript or Go. Each SDK
has two parts: a **worker client** for external-worker protocol v1 and an
**API client** for the application side of REST API v1 (deploy, start
instances, send messages and signals, query instances and history, claim and
complete human tasks, retry incidents). Both are plain REST and JSON, frozen
and described by the generated OpenAPI document (`/api/v3/api-docs`, checked
by `OpenApiContractTest`), so no SDK needs an engine change. All SDKs are
Apache-2.0, like the Java worker SDK.

Language order (decided): Python, .NET, TypeScript, Go. One repository per SDK
(`abada-sdk-python`, `abada-sdk-dotnet`, `abada-sdk-typescript`,
`abada-sdk-go`), each with its own version; `abada-platform` publishes the
OpenAPI document and the conformance suite that every SDK runs. The Java
worker SDK stays in `sdk/java` for now.

- [ ] L1 Conformance kit: the OpenAPI document and the suite published as release assets of `abada-platform` (the suite also as a container); a language-neutral suite run against a real engine in CI, with worker scenarios (fetch-and-lock, heartbeat, complete, failure with `deferred` and `errorCode`, BPMN error, idempotency-key reuse, `409` retry, protocol-version check, unknown fields ignored, agent steps, tool credentials, file download within the lease) and API scenarios (deploy, start, message, signal, query, claim and complete a human task, typed errors, pagination); the Java worker SDK passes the worker scenarios first
- [ ] L2 Python SDK (`abada-sdk-python`, PyPI): worker and API clients, sync and asyncio; the `abada.agent/v1` descriptor, step journal, tool credentials and file inputs, so agents written with Python AI libraries run as governed Abada workers; passes L1
- [ ] L3 .NET SDK (`abada-sdk-dotnet`, NuGet, C#): worker and API clients; current .NET LTS, `async`/`await` with `CancellationToken`, fits ASP.NET Core and worker-service hosts; passes L1
- [ ] L4 TypeScript / JavaScript SDK (`abada-sdk-typescript`, npm): worker and API clients; Node.js LTS first, ESM with types; passes L1
- [ ] L5 Go SDK (`abada-sdk-go`, Go module): worker and API clients; `context.Context` on every call; passes L1
- [ ] L6 Java API client: `sdk/java` gains the API client next to its worker client, so every language offers both; passes L1
- [ ] L7 Release and documentation: each SDK repository publishes its own versions after passing the pinned suite; the engine release gate runs the shipped SDKs against each candidate; a quick-start per language in the user guide; the README, site and claims register list only the SDKs that have shipped

## Track — Business Entities (1.3.0)

Full specifications: [`business-entities-task-specs.md`](business-entities-task-specs.md).
Designed and accepted on 2026-12-05 ([ADR-004](../adr/ADR-004-business-entities.md)).
B1–B4 ship in 1.3.0, the launch release (decided 2026-12-06); B5 follows the launch.
Opt-in and additive: a process without an `entity` block behaves exactly as before.

A process produces a **Business Entity**: a durable business file with an
immutable business key, whose every state is an immutable version, hashed,
chained and signed. The entity outlives the instance. It changes only through
a change request run by one of the change processes its type lists, with a
diff, four-eyes approval and a commit by engine command. Processes can attach
an entity at start or mid-run, to read a pinned version or to change it.

- [x] B0 Decision: ADR-004, task specifications, roadmap entry
- [ ] B1 Entity Types: `ENTITY_TYPE` project resource, validation, graphical Studio editor like the Form Designer with the YAML side by side or behind a switch, Git sync export and import (engine side done: resource kind, schema, rules, validation; see [`entity-types.md`](../reference/entity-types.md))
- [ ] B2 Create and seal: `metadata.entity` with mapping, version 1 sealed in the ending transaction, hash chain, Ed25519 signature, outbox events, read and verify API, Studio entity view
- [ ] B3 Attach: entity on instance start, `entity-attach` node in `read` mode pinned to a version, lineage links, replay on the same version
- [ ] B4 Change requests: several change processes per type with allowed fields, change lock, JSON Patch and diff, four-eyes, agent-proposed patches, commit with optimistic check
- [ ] B5 Compliance: per-entity keys and crypto-shredding for personal data, retention and legal hold, evidence export and offline verifier

## Parallel track — design partners

| By end of | Goal |
| --- | --- |
| M1 | 10 target organisations shortlisted; corrected site live; new brief drafted; one-page pilot offer |
| M2 | 5 conversations; rework-loop demo shown; 2 candidate processes |
| M3 | 1 pilot process scoped in APL with the partner's reviewers |
| M4 | Pilot running on partner infrastructure; first replay-backed proposal reviewed together |

## Cut line

If a milestone slips by more than a week, cut from the bottom, never the exit demo.

| Milestone | Cut first | Never cut |
| --- | --- | --- |
| M1 | T10, T9 labelling | T1, T3, T4, T12 |
| M2 | E6 polish | E2, E3 |
| M3 | E13, E12 SSE (keep polling), then agent-proposed delegation in E20 (keep plain call-process) | E9, E10 |
| M4 | E21, E17, E18 Astro migration | E14, E15 |
| M5 | Nothing: scope frozen 2026-11-12, every task ships in 1.2.0 | S1–S15 |
| M7 | C7 dashboards, then C6 provider matrix beyond Entra ID, then C5 RDS (keep Cloud SQL) | C1, C2, C3, the guardrails |
| M8 | Dedicated tier (launch pooled only), SAML (keep OIDC), second region per continent, Studio usage charts (keep the numbers) | P2, P3, P6, P10, P12 isolation test, the guardrails |

## Deferred (1.2 or later)

Abada MCP
server; BPMN coverage beyond import;
`tenda/` and `orun/` (archive); identity-administration UI beyond the IdP;
infrastructure certification (Track B of the former 1.1 roadmap) — kept as a
release-notes limitation until scheduled.

Call-process and for-each moved out of this list on 2026-09-27 into M3 (E20)
and M4 (E21): governed delegation lets agents coordinate without leaving the
engine's control. Both reuse the E2 token model and the E9 journal rather than
new machinery.

GCP Cloud Storage and AWS S3 object-store backends, and the public-cloud part of
infrastructure certification, moved out of this list on 2026-11-13 into M7
(C4, C8). The SaaS track (multi-tenancy, billing) moved into M8 the same day.

TypeScript and Python worker SDKs moved out of this list on 2026-11-22 into
the SDK track (L2, L4), together with .NET and Go (L3, L5) and an API client
in every language.
