# Engine API v1 contract

Abada 0.11 freezes the public engine API under `/api/v1`. The `/api` prefix is
the servlet context; controller and OpenAPI paths therefore begin with `/v1`.
Existing `/api/v1` clients do not need a URL migration.

## Compatibility policy

- Existing paths, HTTP methods, field names, field types, status meanings and
  machine-readable error-code meanings remain compatible throughout API v1.
- Optional fields, new endpoints, new enum values and new response headers may
  be added. Clients must ignore unknown response fields.
- Removing or renaming a field, narrowing accepted input, or changing a field
  type requires a future API version.
- List bodies remain JSON arrays for compatibility. Pagination metadata is in
  `X-Page`, `X-Page-Size`, `X-Total-Count`, and `X-Total-Pages`.
- `page` is zero-based, `size` is between 1 and 100, and default size is 50.
- Mutations accept an optional `Idempotency-Key`; replaying the same request
  returns its stored result, while reusing the key for different input fails.

The executable compatibility manifest is
`engine/src/test/resources/contracts/api-v1-contract.json`.
`OpenApiContractTest` compares it to SpringDoc's generated document in CI and
also prevents persistence entities from leaking into public schemas.

## Typed errors

Every JSON API error uses this envelope:

```json
{
  "timestamp": "2026-07-19T12:00:00Z",
  "status": 403,
  "code": "ACCESS_DENIED",
  "message": "The authenticated identity does not have permission for this operation",
  "path": "/api/v1/jobs",
  "traceId": "0123456789abcdef0123456789abcdef",
  "details": {}
}
```

Codes are stable machine contracts. API v1 currently defines:
`INVALID_REQUEST`, `BPMN_VALIDATION_FAILED`, `ENGINE_COMMAND_REJECTED`,
`RESOURCE_NOT_FOUND`, `CONCURRENT_MODIFICATION`,
`AUTHENTICATION_REQUIRED`, `ACCESS_DENIED`, `IDEMPOTENCY_CONFLICT`,
`WORKER_LOCK_NOT_OWNED`, `WORKER_LOCK_EXPIRED`, and `INTERNAL_ERROR`; 1.1 and
1.2 added `AGENT_STEP_REJECTED`, `WORK_RETIRED`, `REPLAY_REQUIRED`,
`AI_PROVIDER_TEST_FAILED`, `FORM_INVALID`, and for process files
`FILE_REJECTED`, `OBJECT_STORE_UNAVAILABLE` and `FILE_UNAVAILABLE`.
Messages are for people and may become more precise without a version change.

## Process files

Since 1.2 (M5 S9); the contract is [process files](process-files.md).

| Endpoint | Who | Result |
| --- | --- | --- |
| `POST /v1/projects/{projectId}/tasks/{taskId}/files?field=&name=` | a user who may complete the task (`task:write`) | 201 `{ fileId, name, contentType, size, sha256, state: "PENDING", createdAt }`. Body: the file, with `Content-Length`. 400/413/415 `FILE_REJECTED` (`details.reason`), 503 `OBJECT_STORE_UNAVAILABLE` |
| `GET /v1/projects/{projectId}/files/{fileId}` | the uploader of a pending file; for an attached file, instance readers of the project and the users of the instance's tasks | the bytes, as an attachment; 404 for anyone else; 410 `FILE_UNAVAILABLE` |
| `GET /v1/projects/{projectId}/files/{fileId}/metadata` | as above | the file's metadata and state |
| `DELETE /v1/projects/{projectId}/files/{fileId}` | the uploader, while the file is pending | 204; 409 once attached |
| `GET`, `PUT /v1/projects/{projectId}/file-policy` | members; owners to change | `{ retentionDays }` (null keeps attached files) |
| `GET /v1/external-tasks/{id}/files/{fileId}?workerId=` | the worker holding the task's lease (`worker:execute`) | the bytes of a file attached to the task's instance; for an agent task, only a file its node declares in `files` (404 otherwise); 409 `WORKER_LOCK_NOT_OWNED` without the lease |

Completing a task with a file field takes the file ids; the engine replaces
them by references in the same transaction. Refusals use `FORM_INVALID` with
the file rules listed in [runtime semantics](runtime-semantics.md#forms).

An agent task's locked work (`agentWork`) lists the files its call may read in
`resolvedFiles` (`name`, `fileId`, `fileName`, `contentType`, `sizeBytes`,
`sha256`; never bytes). A `MODEL_CALL` step's `request.files`
(`[{ fileId, sha256 }]`) is checked against them, and the instance's agent-step
evidence returns the verified `files` of each call (1.2, S15).

## Bounded list filters

| Resource | Filters | Stable order |
| --- | --- | --- |
| Process definitions | `key`, `page`, `size` | key ascending, version descending |
| Process instances | `status`, `processDefinitionId`, `page`, `size` | start descending, ID ascending |
| User tasks | `status`, `page`, `size` | start ascending, ID ascending |
| Incidents/jobs | `withException`, `active`, `page`, `size` | ID ascending |
| Instance history | `page`, `size` | occurrence ascending, ID ascending |

The generated document is served at `/api/v3/api-docs`, and Swagger UI at
`/api/swagger-ui.html`.

## APL contract

`GET /api/v1/apl/schema` returns the APL v1 JSON Schema
(`application/schema+json`) this engine accepts: the engine-owned
`apl-v1.schema.json` with `$defs.agentModel.enum` set to the configured
`abada.agent.allowed-models` and an `x-abada-runtime` block
(`languageVersion`, `scriptsEnabled`, `schemaViolations`, `maxSourceBytes`,
`allowedAgentModels`). The response carries an `ETag`; `If-None-Match` returns
`304`.

`POST /api/v1/apl/validate` accepts `{ "source": "<yaml>" }` and validates it
exactly as a deployment would, without persisting anything or writing history.
It returns `200` with `valid`, `processKey` (when the document compiles) and
`issues[]` (`code`, `severity`, `message`, `path`, `elementId`,
`suggestedResolution`) for any well-formed request, including invalid APL;
a missing `source` is `400 INVALID_REQUEST`. Sources over 10 MiB are reported
as an `ERROR` issue.

Both endpoints require an authenticated user and no Abada role. Deployment
responses carry the same warnings: `compatibilityReport.issues` from
`POST /api/v1/processes/deploy` and `validationIssues` from a project document
deploy (omitted when empty). Codes and the warning policy are in
[the APL specification §6.1](apl-specification.md#61-the-apl-contract-endpoints).

## Deployment source (Git commit)

`POST /api/v1/processes/deploy` accepts three optional form fields next to
`file`: `sourceCommit` (a Git commit SHA, 7 to 64 hexadecimal characters,
stored in lowercase), `sourceRef` (for example `refs/heads/main`, at most 255
characters) and `sourceRepository` (the repository URL, at most 500
characters). A ref or repository without `sourceCommit` is `400
INVALID_REQUEST`, and so is a repository URL that carries credentials
(`https://token@host/...`, `scheme://user:password@host/...`); an SSH user
such as `git@host:org/repo.git` is accepted. Nothing is validated against a
Git server: Abada records what the caller sends.

The values are stored on the new definition version and returned as
`source: { repository, ref, commit }` in the deployment response and in
`GET /api/v1/projects/{projectId}/processes/{processKey}/versions`; the
`process.deploy` admin audit event carries `sourceRepository`, `sourceRef`
and `sourceCommit`. A deployment without these fields answers exactly as
before (no `source` key). A deployment whose definition is unchanged returns
the current version with the source recorded when that version was created:
versions are immutable. With an `Idempotency-Key`, the source fields are part
of the request fingerprint only when they are given.

The CI recipe that uses these fields is the user guide page "Deploy from Git
with CI"; its script is [`scripts/ci/abada-git-deploy.sh`](../../scripts/ci/abada-git-deploy.sh)
and `.github/workflows/git-deploy-recipe.yml` runs it against a real engine on
PostgreSQL.

## Task decisions

A task whose definition declares outcomes (APL `outcomes`, BPMN
`abada:outcomes`) lists them on its detail as `outcomes: [{name,
commentRequired}]` (empty for an ordinary task). It is finished with
`POST /api/v1/projects/{projectId}/tasks/{taskId}/decision` (project
operators and viewers who may complete the task) or
`POST /api/v1/tasks/{taskId}/decision` (default project), with the body
`TaskDecisionRequest { outcome, comment?, variables? }`. The response is a
`TaskActionResponse` with status `Decided`. `400` for an undeclared outcome, a
missing required comment, a comment over 4 000 characters, variables that set
`<id>_outcome`/`<id>_comment`, or a task without outcomes; `/complete` on a
task with outcomes is `400` too. `Idempotency-Key` is honoured; its fingerprint
uses a digest of the comment, never the text.

## Incidents

`GET /api/v1/projects/{projectId}/incidents` lists a project's incidents,
newest first (`open=true` by default; `page`, `size` ≤ 100), for project
viewers, operators and owners; `processInstanceId` narrows the list to one
instance of the project (an instance of another project yields an empty list). `GET /api/v1/process-instances/{id}/incidents`
lists one instance's incidents, open and resolved (operations read scope).
Each `IncidentDTO` has `id`, `projectId`, `processInstanceId`, `tokenId`,
`activityId`, `type`, `message`, `createdAt`, `resolvedAt` and `resolution`
(`RETRIED`, `INSTANCE_CANCELLED`, `INSTANCE_FAILED`). Types are
`LOOP_EXHAUSTED`, `MISSING_CORRELATION_KEY` and `WORK_FAILED` (task work failed
its last attempt, or a user task was failed, with no `on_error`). An incident
is opened in the same transaction as the state change that caused it.

`POST /api/v1/process-instances/{id}/incidents/{incidentId}/retry` (operations
write scope) and `POST /api/v1/projects/{projectId}/incidents/{incidentId}/retry`
(project operators and owners) restart the stopped token — or, for
`WORK_FAILED`, reopen the failed work with its full attempt budget — and
resolve the incident; `204` on success, `404` for an unknown incident or a
non-member, `400 ENGINE_COMMAND_REJECTED` for an incident already resolved.
Both accept an optional body `{ "model": "...", "reason": "..." }` for a
`WORK_FAILED` incident of agent work: the task runs on that model, which must
be on `abada.agent.allowed-models`; `reason` is required and recorded with
`fromModel`, `toModel` and the actor in `INCIDENT_RETRIED` history. Any other
incident, a model outside the allow-list or a missing reason is `400`. The
override applies to that task only.

`POST /api/v1/jobs/{jobId}/retries` and
`POST /api/v1/projects/{projectId}/jobs/{jobId}/retries` accept the same
optional `model` and `reason` next to `retries`, and resolve the job's open
`WORK_FAILED` incident. A completed or cancelled job cannot be retried (`400`).

## Project-scoped APL authoring

`POST /api/v1/projects/{projectId}/authoring/generate` accepts `prompt`, a
`CREATE` or `REFINE` mode, and `baseAplSource` for refinement. It requires an
explicit active-project `OWNER` or `MAINTAINER` membership; global platform
administration does not bypass this product-authoring boundary.

The response contains a review-only `aplSource`, `provider` (`LLM`), optional
`model`, `attempts`, and non-sensitive `warnings`. Earlier releases could also
return `LOCAL_FALLBACK`, a fixed template that ignored the request; it is no
longer produced.

The model is told about APL from the language's own JSON Schema, so the node
types and fields it knows are exactly the ones the engine accepts.

- **`CREATE`** asks for a whole document. The prompt includes decomposition
  rules and a worked example: extraction goes to an `agent`, branching to a
  `condition` or `decision-table`, approval or validation by a role to a
  `human-input`, and actions to an `engine-task`. The Engine validates the
  candidate with `AplParser` and retries an invalid one at most twice, feeding
  back each problem's path and message. It also compares the candidate's shape
  with the request: a request that branches ("if … otherwise") but has no
  routing node, or asks a person to approve or validate but has no human step,
  is sent back once per remaining attempt. If every attempt stays incomplete,
  the last valid candidate is returned with `warnings` naming what it misses.
  With no model configured the endpoint returns `409`. It also returns `409`
  when no valid candidate comes back, with the engine's last validation
  problem or the fact that the provider did not answer. It never returns a
  template in place of a generated process.
- **`REFINE`** works as a **patch**: the model answers with a short list of
  operations (`addNode`, `removeNode`, `updateNode`, `setEntry`) and a one-
  sentence `summary`; the Engine applies them, validates the result and repairs
  at most twice. Nodes the operations do not name are left exactly as they were,
  and a node cannot be renamed by a patch. The response adds `summary` and
  `patch` (the operations applied). Re-serialising the document drops YAML
  comments. With no model configured, or when no valid patch comes back, the
  endpoint returns `409` instead of a starter: a refinement is never faked.

This endpoint never persists or deploys its candidate; Studio shows the nodes
it added, changed or removed and requires an explicit Apply action.

## Version history and rollback

- `GET /api/v1/projects/{projectId}/processes/{key}/versions` lists versions newest
  first: version, deployment id, checksum, deployer, time, `origin`
  (`DEPLOY`, `ROLLBACK`, `INSIGHT`), `rollbackOf`, the rollback comment, the
  Insight proposal that adopted it, running instances and whether it is current.
- `GET .../versions/{from}/diff/{to}` returns a unified source diff
  (`identical`, `tooLarge`, `unified`).
- `POST .../versions/{version}/rollback` with `{ "comment", "expectedLatest" }`
  deploys that version's source as the next version and returns the new
  definition. `comment` is required (at most 1000 characters). Errors: `400`
  without a comment or with a dependency that no longer resolves (typed
  deployment errors), `404`, `409` for a stale `expectedLatest` or a version that
  is already current.

Reading needs any project role; rolling back needs project `OPERATOR`,
`MAINTAINER` or `OWNER` and the deployment authority (`process:deploy`,
`process:control`, the deployer or process-controller group, or an administrator).
See [runtime semantics](runtime-semantics.md#rollback).

## Replay of a proposal

Under `/api/v1/projects/{projectId}/insight/proposals/{proposalId}/replays`:

- `POST` with `{ "cases", "budgetUsd" }` (both optional) selects the cases and
  returns a `PLANNED` run with an estimated cost; nothing is spent. One active
  run per proposal; only a proposal under review can be replayed.
- `POST .../{runId}/start` starts it; `POST .../{runId}/cancel` stops it.
- `GET` lists the proposal's runs; `GET .../{runId}` returns the run with its
  aggregate and cases (state, reason, first divergence, original and replayed
  path, tools skipped, cost).

Policy: `PUT .../insight/policies/{key}` accepts `replayRequired` and
`replayMinCases`; an approval that the policy refuses returns `409` with code
`REPLAY_REQUIRED`. See [Insight loop](insight-loop.md#replay-before-approval).

AI providers (1.1.1): saving a provider makes a live test call first; when it
fails, `PUT /v1/ai-providers/{id}` and `PUT /v1/insight/config/ai` return `422`
with code `AI_PROVIDER_TEST_FAILED` and save nothing. Provider model lists
(`GET /v1/ai-providers/models`, `POST /v1/ai-providers/{id}/models/refresh`)
and price sources (`GET /v1/model-prices/effective`, `GET /v1/model-prices/catalog`,
`POST /v1/model-prices/catalog/refresh`) are additive. See
[AI providers](ai-providers.md).

## Project event stream

`GET /api/v1/projects/{projectId}/events/stream` streams the project's
lifecycle events as Server-Sent Events (`text/event-stream`). Any project member
may listen; others get `404`.

- Each event carries ids only: `id` is the event's sequence number, `event` its
  type (`PROCESS_STARTED`, `TASK_CREATED`, `AGENT_TOOL_STEP`, …) and `data` is
  `{seq, eventType, processInstanceId, activityId, occurredAt}`. Variables,
  details, actors and payloads are never streamed: clients reload what they
  show through the regular endpoints.
- Every replica streams every project's committed events (it tails the outbox),
  so a client may reconnect to any replica. Send `Last-Event-ID` (or
  `?lastEventId=`) to resume after a sequence number; a resume point more than
  1,000 events behind gets a `reset` event instead, telling the client to
  reload.
- A `:heartbeat` comment comes every 15 seconds; the server ends a stream after
  30 minutes, and on shutdown, and the client reconnects with its last id.
- Send `Accept: text/event-stream, application/json` so refusals come back as
  typed JSON errors. Browsers read the stream with `fetch` (an `EventSource`
  cannot send the bearer token).
- `abada.events.stream.enabled` (default `true`), `poll-interval-ms` (500),
  `gap-hold-ms` (5000) and `heartbeat-ms` (15000) tune the stream.

## Worker health

`GET /api/v1/projects/{projectId}/workers/health` returns the operational
liveness and incident state of every bound (or attempted) external
worker/topic in the project: principal, topic, binding status, derived
liveness (`ONLINE`, `OFFLINE`, `ERROR`), last heartbeat, last success, last
rejection message and timestamp, consecutive failures and the last reported
worker id. It is readable by `VIEWER`, `OPERATOR` and `OWNER` memberships.

The engine records a worker heartbeat on every `fetch-and-lock` poll
(debounced to at most one write per ten seconds per topic), and records any
rejected fetch — unbound worker, topic outside the binding — as a durable
error row, so a failing agent worker is visible in the operations surface
instead of only its own container logs. Rows are operational metadata, not
workflow state; writes never block or fail the fetch, and records older than
24 hours are not returned.

First-party engine workers (by default the `service-account-abada-agent-worker`
principal bound to topic `abada:agent`, overridable via `abada.workers.first-party`)
are bound to every project automatically: on project creation, and through an
idempotent startup sweep that backfills projects created before the principal
first appeared. Manual `PUT .../workers/{principalId}` bindings are still
supported for third-party workers.

## Platform administration

The Keycloak Admin API is proxied under `/api/v1/admin/**` so operators do
not need access to the IdP console. Every endpoint requires the `abada-admin`
authority (mapped from the `abada-admin` group via the JWT `groups` claim,
or directly in trusted-proxy mode). When the proxy is not configured
(`ABADA_KEYCLOAK_*` env vars missing), the endpoints return `503` with an
empty body and the `/status` endpoint reports `configured: false`.

| Method | Path | Purpose |
| --- | --- | --- |
| `GET` | `/api/v1/admin/status` | Reports whether the identity proxy is configured and which realm it targets. Safe to poll. |
| `GET` | `/api/v1/admin/users?query=<term>` | Lists Keycloak users; `query` is a substring over `username`, `email`, `firstName`, `lastName` and is forwarded as-is to Keycloak. |
| `GET` | `/api/v1/admin/users/{id}` | Returns a single user with their group memberships. |
| `POST` | `/api/v1/admin/users` | Creates a user. Body is `CreateUserRequest` (`username`, `email`, `firstName`, `lastName`, optional initial `password`, optional `enabled`, optional `groupIds`). Returns the created user with Keycloak-assigned `id`. |
| `PUT` | `/api/v1/admin/users/{id}` | Updates mutable profile fields and the `enabled` flag. Group membership is changed through the dedicated endpoints below. |
| `PUT` | `/api/v1/admin/users/{userId}/groups/{groupId}` | Adds the user to a Keycloak group. Idempotent: a duplicate call returns `204`. |
| `DELETE` | `/api/v1/admin/users/{userId}/groups/{groupId}` | Removes the user from a Keycloak group. Idempotent. |
| `GET` | `/api/v1/admin/groups` | Lists Keycloak groups with member counts. |
| `POST` | `/api/v1/admin/groups?name=<group>` | Creates a top-level Keycloak group. |

### Constraints

- These endpoints **mutate IdP state**. They are not part of the engine
  persistence model; a successful call is not transactional with the engine
  database.
- The engine never returns the service-account `clientSecret`, the user's
  `password`, or any other IdP-managed credential to the browser.
- Mutations are not idempotent at the engine layer (Keycloak does not echo an
  `Idempotency-Key` back); clients must rely on UI-level guards or knowledge
  of the realm.
- The principal cache (`PrincipalEntity`) is populated lazily on first
  authenticated request, so a freshly created user becomes project-searchable
  only after their first sign-in to the engine — see
  [`docs/operations/studio-administration.md`](../operations/studio-administration.md).
- Each successful change is recorded in the administration audit trail (below)
  once Keycloak has accepted it, in its own transaction; a refused call is
  recorded as `DENIED`. Passwords are never recorded.

### Administration audit trail (1.2)

Every administrative change and every refused attempt, newest first. Administrator
role only; a refused read is itself recorded (`audit.read`, `DENIED`).

| Method | Path | Behavior |
|---|---|---|
| `GET` | `/api/v1/admin/audit` | One page of events. Filters (all optional, exact match): `from`, `to` (ISO-8601 instants, `to` exclusive), `actor`, `action`, `targetType`, `targetId`, `projectId`, `outcome` (`SUCCESS`, `DENIED`). `limit` 1–200 (default 50). `cursor` continues with older events (the previous page's `nextCursor`); `after=<id>` returns only events newer than `id`, for live updates. Answers `{ items, nextCursor }`, `Cache-Control: no-store`. |
| `GET` | `/api/v1/admin/audit/export` | The same filters as CSV (`text/csv`, attachment), newest first, at most 10 000 rows. Cells a spreadsheet would read as a formula are prefixed with `'`. |
| `GET` | `/api/v1/admin/audit/catalog` | The recorded actions and outcomes, for filters. |

An event is `{ id, occurredAt, actor, actorPrincipalId, actorRoles, action,
targetType, targetId, projectId, outcome, traceId, clientIp, details }`.
`details` holds non-sensitive before/after values (`{ field: { before, after } }`)
or facts such as `apiKeyChanged: true`; secrets, tokens and key material are
never written. A change the database holds is recorded in its own transaction,
so a rolled-back change leaves no `SUCCESS` event; PostgreSQL refuses UPDATE,
DELETE and TRUNCATE on the table. Actions: `user.create`, `user.update`,
`user.group.assign`, `user.group.revoke`, `group.create`, `project.create`,
`project.update`, `project.archive`, `project.restore`, `project.member.put`,
`project.member.remove`, `project.worker.put`, `ai-provider.save`,
`ai-provider.delete`, `tool-credential.save`, `tool-credential.delete`,
`evidence-policy.update`, `file-policy.update`, `insight-policy.update`,
`process.deploy`, `process.rollback`, `proposal.review`, `proposal.adopt`,
`audit.read`.

### Error envelope

The proxy maps Keycloak errors into the standard v1 `ErrorResponse` envelope.
A `409` from Keycloak (for example, duplicate `username` or `email`) is
returned as-is with `code: ENGINE_COMMAND_REJECTED`. A misconfigured
`abada-admin-api` client returns `503` with an empty body and
`configured: false` from `/status`.

