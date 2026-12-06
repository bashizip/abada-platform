# Abada Process Language (APL) — Technical Specification

- Status: **Implemented** — Studio deploys native YAML and `AplParser`
  compiles it directly to the executable graph. BPMN remains an import and
  backward-compatibility format.
- Version documented: `abada.io/v1`
- Applies to: Abada Studio authoring pipeline and the Abada Engine deployment
  contract. Relates to [ADR-002](../adr/ADR-002-native-decision-tables-deterministic-wall.md),
  [Abada-native BPMN extensions](../bpmn/abada-native-extensions.md),
  [BPMN support](../reference/bpmn-support.md) and
  [runtime semantics](../reference/runtime-semantics.md).

---

## 1. Overview & Design Philosophy

APL (Abada Process Language) is Abada's YAML-based process definition
language. It is the canonical, human-readable representation of a workflow in
**Abada Studio**: the canvas is serialized to APL and deployed as YAML. The
engine parses it natively and stores the immutable source in PostgreSQL. BPMN
can be imported and converted to APL; legacy BPMN deployments remain runnable.

> **Plain-language guide:** for a node-by-node walkthrough with simple
explanations, every property, and the BPMN equivalent of each node, see
[APL Node Reference](apl-node-reference.md). It is the companion to this
specification and the contract for the Studio property panel.

### 1.1 Why YAML

- **Human-readable configuration-as-code.** A workflow is a plain text file a
  reviewer can read, diff and version-control. There is no vendor XML
  vocabulary to learn: an `agent` step, an `approval-gate` and a
  `decision-table` are declared with their intent, not with BPMN boilerplate.
- **Comments.** YAML comments (`#`) are first-class citizens. Studio and
  AI-assisted tooling use them to annotate workflows with rationale, policy
  references, and explainability hints that never leak into execution.
- **AI-friendly.** YAML's indentation-based structure and comment support make
  it a stable target for generated edits: an LLM can propose a change to one
  rule of a decision table as a small, reviewable diff.

### 1.2 Runtime architecture

| Concern | Implemented contract |
| --- | --- |
| Authoring format | APL YAML in Studio (`lib/apl/`) |
| Deployment artifact | `.apl.yaml`, `application/yaml`, strict validation |
| Engine input | native APL or backward-compatible BPMN XML through one schema dispatcher |
| Definition store | immutable, versioned, checksummed original source plus `APL_NATIVE` / `BPMN_XML` schema type |

There is no XML compilation step on the native path. Existing BPMN is converted
at the Studio import boundary, not round-tripped during deployment.

### 1.3 Alignment with the platform doctrine

APL expresses the doctrine recorded in ADR-002 — *the table is the law,
agents are the advice*:

- **Agent nodes** (`agent`) represent probabilistic work (LLM calls) and become
  durable external tasks (`abada:agent` topic) that never advance
  BPMN state outside engine commands.
- **Decision tables** (`decision-table`) represent deterministic rules
  executed by the engine **inside the workflow transaction** — reproducible,
  auditable, and impossible to bypass with a model output.
- **Approval gates** (`approval-gate`) put a human between probabilistic and
  deterministic steps.
- **Conditions** (`condition`) route on real instance variables.

---

## 2. Document Structure & Core Syntax

### 2.1 Top-level schema

An APL document is a single YAML mapping with exactly three top-level keys.
The machine-readable contract is the JSON Schema
[`engine/src/main/resources/apl/apl-v1.schema.json`](../../engine/src/main/resources/apl/apl-v1.schema.json),
served by every engine at `GET /api/v1/apl/schema` (see §6.1).

```yaml
version: abada.io/v1      # required — document language version
metadata:                 # required — authoring metadata
  key: <string>           # optional — stable process key, [a-z][a-z0-9_-]{0,127}
  name: <string>          # required — human-readable name (key derived from it when omitted)
  description: <string>   # optional
  owner: <string>         # optional
  category: <string>      # optional — workflow category
  variables:              # optional — declared instance variables (§5.3)
    - name: <identifier>  #   required — [A-Za-z_][A-Za-z0-9_]*
      type: <type>        #   optional — string|number|integer|boolean|object|list|any (default any)
      required: <bool>    #   optional — default false (documentation; not checked on the start payload yet)
      description: <string>
      sensitive: <bool>   #   optional — default false; masked in redacted agent evidence
  entity:                 # optional — Business Entity this process creates (ADR-004)
    type: <typeKey>       #   required — an Entity Type of the project
    mode: create          #   optional — create (default); read and change come later
    seal_on: end          #   optional — end (default): sealed when the instance completes
    mapping:              #   required — entity field to expression, e.g. full_name: ${applicant.name}
flow:                     # required — the executable graph
  entry: <nodeId>         # required — id of the start node
  nodes: [ <APLNode>, ... ]  # required — at least one node
```

`metadata.variables` declares the variables expressions may read: the start
payload and anything written by an `engine-task`, `script` or `human-input`
node. Declarations are checked statically (§6.1); the engine does **not** yet
enforce them on the start payload. A declaration with `sensitive: true` is
masked in redacted agent and decision-input evidence (§3.2.2, §4.5): fields with that name and the
variable's value wherever it appears.

`metadata.entity` makes the process create a Business Entity: when an
instance completes, the engine seals version 1 of an entity of that type from
the mapped fields only, hashed, chained and signed, in the same transaction.
The deployment checks the mapping against the project's Entity Type and pins
that type's version. See [`business-entities.md`](business-entities.md).

- `version` is currently `abada.io/v1`. It is the APL language version, not a
  process semantic version.
- `metadata.name` is sanitized to a process key at compile time: all
  non-alphanumeric characters become `_` and the result is lowercased
  (e.g. `KYC Onboarding V1` → `kyc_onboarding_v1`). The engine keys
  definitions and versions by this id.
- `flow.entry` identifies the start node. Studio derives it from the
  `webhook` node when serializing. `AplParser` enforces that it references the
  document's single webhook start.

### 2.2 Node base shape

Every node in `flow.nodes` is a mapping with the following common keys:

```yaml
- id: <string>          # required — unique within the document; becomes the BPMN element id
  type: <APLNodeType>   # required — see §3
  description: <string> # optional — becomes the BPMN element name
  next: <nodeId>        # optional — linear successor (forbidden on `condition`)
  ui: { x: <int>, y: <int> }  # optional — layout hint for Studio rendering
```

- `id` must be unique and is used as the BPMN element id verbatim.
- `description` becomes the BPMN `name` attribute. **Important:** for
  `approval-gate` the description is what the engine shows as the task name —
  the Studio Run panel matches tasks against it.
- `next` wires the linear sequence flow (`sourceRef → targetRef`). `condition`
  and `parallel` nodes must **not** set `next` together with their
  branching key (`rules` / `branches`); see §3.4 and §3.8.
- `ui` is a Studio layout hint with no runtime meaning. Studio keeps saved
  positions as authored and auto-lays-out a document that has none.

### 2.3 Loops

A cycle in the flow is allowed only when the node it returns to — the *loop
step* — declares its bound:

```yaml
- id: draft
  type: agent
  loop:
    max_iterations: 3        # required, 1–1000
    on_exhausted: escalate   # optional: where to go when the limit is reached
  next: review
```

- Every cycle must return to a node that declares `loop.max_iterations`;
  otherwise deployment fails with `ABADA-APL-VALIDATION-001` ("cycle back to
  node … needs a bound"). A cycle cannot return to the `webhook` start, nor to
  a `parallel` or `inclusive` gateway (it would become a join waiting for a
  branch that never comes); return to a task or a `condition` instead.
- Entering the loop step forward starts a pass at 1; each return through the
  cycle adds 1. The engine writes the count to the variable `<id>_iteration`
  (e.g. `draft_iteration`), readable in conditions and prompts. Passes are
  counted per token, so parallel branches looping on one step are bounded
  independently.
- When a return would exceed `max_iterations`, the token goes to
  `on_exhausted`. Without it the token stops at the loop step and the engine
  opens a `LOOP_EXHAUSTED` incident; the instance stays running until an
  operator retries the incident (a fresh pass) or cancels the instance. `on_exhausted` must leave the loop: a target that can
  reach the loop step again is rejected, because re-entering it forward would
  restart the count.
- A `loop` on a node that no cycle returns to is a warning (it has no effect).
- Waits inside a loop (user tasks, external tasks, message, signal and timer
  catches) are created afresh on every pass.

### 2.4 Formatting conventions

- Two-space indentation; one node per list item under `flow.nodes`.
- Node type is always the second key after `id` for readability.
- **Comments** are encouraged above any node whose intent is not obvious,
  especially inside decision tables (each `when` clause benefits from a
  one-line rationale). Comments are preserved by the Studio round trip but are
  never emitted into compiled BPMN.
- String expressions that reference variables must use the `${...}` form
  (§5). Free-text labels are descriptions and must never be confused with
  conditions.

### 2.5 Canonical vs. vision-compatible forms

APL accepts two shapes for some constructs and always **stringifies to the
canonical vision form**:

| Construct | Accepted input shapes | Canonical serialization |
| --- | --- | --- |
| `decision-table.inputs` | ordered array `[{name, expr}]` **or** map `{name: "${...}"}` | map |
| `decision-table.rules[].otherwise` | flattened `otherwise: true` + sibling `then` **or** wrapper `otherwise: {then: {...}}` | wrapper |

`normalizeTableInputs` and `resolveRuleOutcome` (Studio `lib/apl/parser.ts`)
are the single implementation of these normalizations, so hand-authored,
AI-generated and Studio-authored APL converge on one shape.

### 2.6 Boundaries, service levels and fallback models

A step that waits for work — `agent`, `engine-task`, `human-input` (and its
alias `approval-gate`) — can leave through a **boundary** instead of its
`next`. A boundary is engine semantics, not a gateway: the engine decides when
it fires, inside the command that observes the condition.

```yaml
- id: draft
  type: agent
  model: gemini-3.6-flash
  fallback_models: [gemini-3.7-flash]   # tried only while the model before is unavailable
  on_timeout: { after: PT1H, then: manual }
  on_error: manual
  next: review
- id: review
  type: human-input
  assignees: [reviewers]
  sla_hours: 4                          # escalate in place after 4 hours
  escalate_to: [managers]
  on_timeout: { after: P3D, then: expired }
  next: done
```

| Boundary | On | Fires when | Outcome variable |
| --- | --- | --- | --- |
| `on_low_confidence` | agent | the result's `_confidence` is missing or below `confidence_threshold` | `LOW_CONFIDENCE` |
| `on_invalid_output` | agent | the result violates `output_schema` or the completion shape | `INVALID_OUTPUT` |
| `on_error` | agent, engine-task, human-input | the worker reports a BPMN error (matched by `code`), the **last attempt fails** (code `WORK_FAILED`), or a user task is failed (`WORK_FAILED`) | `ERROR`, plus `<id>_error_code` |
| `on_timeout` | agent, engine-task, human-input | the step was not left within `after` (ISO-8601 duration, `PT1S`–`P365D`), counted from entering it — retries and rate-limit waits included | `TIMEOUT` |

- **Interrupting.** When a boundary fires, the step's unfinished work is
  retired in the same transaction (the external task or user task becomes
  `CANCELLED`, its timers are cancelled) and the token continues at the
  target. A worker or user acting on retired work is rejected.
- **Variables.** The engine writes `<id>_outcome` (and `<id>_error_code` for
  errors). A normal completion of a step with boundaries writes
  `<id>_outcome = 'OK'` and clears an earlier error code.
- **Unrouted failure fails loudly.** A last failed attempt with no `on_error`
  catching `WORK_FAILED` opens a `WORK_FAILED` incident; the token keeps
  waiting until an operator retries the incident or cancels the instance.
  A BPMN error without a matching route still fails the instance.
- **Service level.** `sla_hours` (number of hours, `0 < h ≤ 8760`; alias
  `slaHours`) gives the task a due time. When it passes with the task still
  open, the engine **escalates it in place**: the task stays open and
  assigned as it was, the `escalate_to` groups become candidates too, and
  `TASK_SLA_BREACHED` is recorded in history and the outbox. Use
  `on_timeout` when the step must stop instead. `escalate_to` requires
  `sla_hours`.
- **Fallback models.** `fallback_models` (at most 3, each on
  `abada.agent.allowed-models`, none repeating `model`) are tried in order by
  the worker only while the model before is *unavailable* (HTTP 429, quota,
  408, 5xx, timeout, unreachable). Invalid output and low confidence are
  contract outcomes and never switch the model. When every model is
  unavailable the attempt is *deferred*: it does not consume `max_attempts`
  and is retried after the provider's `Retry-After`, with a growing delay
  (see runtime semantics).
- **Files.** `files` maps names to CEL expressions that give a file
  reference or a list of them (from a `file` field of a task form). It is
  default-deny like `inputs`: only these files reach the model, which reads
  them as images or PDF. At deployment each expression must compile, names
  match `[A-Za-z_][A-Za-z0-9_]{0,63}` (at most 10) and none is also an input;
  `max_files` (1–20, default 5) needs `files`. When the work is locked the
  engine checks every referenced file is attached to this instance and within
  `max_files` and `abada.agent.files.max-bytes`; otherwise the step fails with
  `AGENT_FILE_INVALID` or `AGENT_FILE_LIMIT`. A value that is null (an
  optional upload left empty) is no file. The worker's typed errors are
  `AGENT_FILE_INTEGRITY` (bytes differ from the engine's sha256) and
  `AGENT_FILE_UNSUPPORTED` (no model of the chain reads a declared type).
  Instructions inside a document are data, never a change of the contract.
- **Loops.** A boundary may return to an earlier step; that cycle needs a
  `loop` bound like any other (§2.3).
- Boundaries replace the synthetic `<id>__outcome` gateway used before 1.1;
  the suffix `__outcome` stays reserved in node ids.


### 2.7 Review outcomes

A human task can ask its reviewer for a **decision** instead of a plain
completion:

```yaml
- id: review
  type: human-input
  assignees: [reviewers]
  outcomes:
    approve: { next: publish }
    reject:  { next: draft, comment: required }
```

- `outcomes` declares 2–6 decisions. Names are lowercase letters, digits and
  underscores, starting with a letter (at most 32 characters). Each has a
  `next` and an optional `comment: required | optional` (default `optional`).
- A node with `outcomes` declares no `next`: every exit is an outcome's
  `next`. It may still declare `sla_hours`, `escalate_to`, `on_timeout` and
  `on_error`. An outcome that returns to an earlier step is a cycle and needs
  a `loop` bound there (§2.3).
- The reviewer submits the decision with the decision endpoint
  (`POST .../tasks/{taskId}/decision {outcome, comment, variables}`). The
  engine rejects an undeclared outcome, a missing required comment, a comment
  over 4 000 characters, and a plain completion of the task — with no change.
- The engine writes `<id>_outcome` (the decision) and `<id>_comment` (the
  trimmed comment, or `null` when none is given, so an earlier pass's comment
  never carries over). A later step reads them like any variable; an agent's
  prompt can quote the comment:

  ```yaml
  - id: draft
    type: agent
    prompt: "Draft the offer. Reviewer feedback on the previous draft, if any: ${review_comment}"
    loop: { max_iterations: 3, on_exhausted: escalate }
    next: review
  ```

- History records `TASK_COMPLETED` with the outcome and the comment length;
  the comment text stays in the process variable only.

### 2.8 Agent routes

An agent may **choose the next step**, but only among routes its node
declares, and the engine checks the choice:

```yaml
- id: triage
  type: agent
  model: gemini-3.6-flash
  prompt: "Route this request: ${request_text}"
  confidence_threshold: 70
  routes:
    refund:   { next: refund, description: The customer asks for money back, when: "amount <= 500.0" }
    escalate: { next: manual, description: Anything unclear, angry or legal }
    clarify:  { next: ask_customer, description: The request misses the order number }
  on_low_confidence: manual
  on_invalid_output: manual
```

- `routes` declares 2–8 routes, named like outcomes (§2.7). Each has a `next`,
  a `description` (1–500 characters; the model chooses by it) and an optional
  CEL `when`. A node with `routes` declares no `next`; `routes` on any other
  node type is an error. A route back to an earlier step is a cycle and needs
  a `loop` bound (§2.3).
- The engine adds a required `route` property (an enum of the route names,
  described with each route's description) to the node's output contract:
  merged into an object `output_schema`, or the whole contract when the node
  declares none. An `output_schema` that does not describe an object, or that
  declares `route` itself, is an error. The worker sees the contract as any
  other output schema.
- On completion the engine validates the result as usual. A missing or
  undeclared `route` is invalid output (`on_invalid_output`, otherwise a
  failed attempt). Low confidence takes `on_low_confidence` as before, whatever
  route was named.
- A route's `when` is evaluated by the engine over the instance variables and
  the agent's result variable. `false` vetoes the route: the result is
  treated as invalid output. An expression that cannot be evaluated (for
  example a missing variable) rejects the completion with
  `EXPRESSION_EVALUATION_FAILED`; nothing changes.
- An allowed route writes `<id>_route` and `<id>_outcome = OK`, leaves through
  the route, and records `ROUTE_TAKEN` with the route, its target and the
  confidence. `<id>_route` is cleared when the agent leaves another way.
- Routes are APL-only: the Studio's BPMN export does not carry them (as for
  review outcomes).

---

### 2.9 Task forms

A `human-input` node's `formKey` names a FORM project resource
(`forms/<key>.json`). The form is part of the contract, and the engine
enforces it, not only the browser:

- **Pinned at deploy.** Deploying the definition resolves the key, validates
  the form and stores its schema with that version
  (`process_definitions.form_snapshots`). Editing the form later changes only
  versions deployed after the edit; tasks already open keep their rules.
  A rollback redeploys and pins the current form. A key that resolves to no
  FORM resource is not an error (the task then has no engine-checked form).
- **Checked on completion.** Completing or deciding the task validates the
  submitted values against the pinned schema inside the completion
  transaction. A broken rule refuses the whole command (HTTP 422,
  `FORM_INVALID`, `details.violations: [{ field, rule }]`; values are never
  echoed or logged). A field hidden by `visible_when` is never required and a
  value submitted for it is discarded. Variables the form does not declare
  pass through. A required field may be satisfied by the variable's current
  value.
- **Schema.** `fields` (the flat list; `id` is the variable written) and an
  optional `layout` of `sections` → `rows` (1–4 fields, `span` 1–4, widths
  add up to at most 4) and optional wizard `steps` (each section in exactly
  one step, in order). Field types, rules and `visible_when` are listed in
  [`apl-node-reference.md`](apl-node-reference.md#task-form-schema).
- **`visible_when`** is a portable CEL subset (identifiers, literals, lists,
  `== != < <= > >=`, `in`, `&& || !`, unary `-`, parentheses, `size(x)`)
  that the Studio and the engine evaluate identically: a missing variable is
  `null`, ordering anything but two numbers or two strings is `false`, and a
  field is shown only when the result is `true`. Member access and other
  functions are refused at deploy.
- **Patterns** are RE2 (linear time) and must match the whole value; RE2
  syntax a browser reads differently (`(?i)`, `(?P<…>)`, `\z`, `[[:alpha:]]`,
  look-around, back-references) is refused at deploy.

```json
{
  "title": "Supplier onboarding",
  "fields": [
    { "id": "vat_registered", "type": "boolean", "label": "Registered for VAT" },
    { "id": "vat_id", "type": "string", "label": "VAT number", "required": true,
      "pattern": "[A-Z]{2}[0-9A-Z]{8,12}", "visible_when": "vat_registered == true" },
    { "id": "annual_spend", "type": "currency", "currency": "EUR", "label": "Expected annual spend", "min": 0 }
  ],
  "layout": { "sections": [ { "id": "company", "title": "Company",
    "rows": [ ["vat_registered", { "field": "vat_id", "span": 2 }, "annual_spend"] ] } ] }
}
```

## 3. Node Types & Primitives Reference

The current APL node vocabulary (Studio `lib/apl/types.ts`):

```
webhook | agent | engine-task | script | condition | approval-gate | decision-table | inclusive | parallel | event-gateway | message-catch | timer | signal | end
```

### 3.1 `webhook` — trigger node

Compiles to the runtime start-event primitive. One document has exactly one webhook.

```yaml
- id: onStart
  type: webhook
  description: Loan application received
  next: extractAgent
```

| Field | Type | Required | Notes |
| --- | --- | --- | --- |
| `id` | string | yes | becomes the start event id |
| `description` | string | no | start event name |
| `next` | nodeId | yes | the first executable step |

Engine behavior: starting an instance begins token execution from the start
event; the initial payload is the top-level instance variable map.

### 3.2 `agent` — LLM execution node

Compiles directly to a service-task node that creates an **external task** on
topic `abada:agent`. Its optional `agentWork` payload follows the versioned
`abada.agent/v1` external-worker profile. Agents are probabilistic and are the
"advice" in the ADR-002 doctrine.

```yaml
- id: extractAgent
  type: agent
  profile: abada.agent/v1
  description: Extract structured application data
  model: gemini-3.6-flash
  prompt: |
    Extract {income, creditScore, requestedAmount} from the payload.
    Return strict JSON only.
  tools:
    - crm/get_customer
  inputs:
    payload: ${payload}
  result_variable: extracted
  output_schema: { type: object }
  confidence_threshold: 85
  temperature: 0.2
  max_tokens: 2048
  timeout_ms: 60000
  max_attempts: 3
  retry_backoff_ms: 2000
  next: creditRules
```

| Field | Type | Required | Notes |
| --- | --- | --- | --- |
| `profile` | string | no | default and only supported value: `abada.agent/v1` |
| `model` | string | no | worker/provider model; worker default when omitted |
| `prompt` | string | no | multi-line YAML block scalars supported |
| `inputs` | map | no | named process-variable bindings |
| `result_variable` | string | no | completion variable; default `<nodeId>_result` |
| `output_schema` | map | no | requires a JSON-object response |
| `tools` | list | no | `<server>/<tool>` or `{ ref, policy }` from the project's tool servers (§3.2.1); resolved and frozen at deployment |
| `confidence_threshold` | number | no | 0–100 |
| `temperature` | number | no | 0–2 |
| `max_tokens` | integer | no | positive provider response bound |
| `timeout_ms` | integer | no | 1–3,600,000 |
| `max_attempts` | integer | no | 1–20 durable attempts |
| `max_turns` | integer | no | 1–32, default 8: answered model calls per attempt while using tools (a call that failed, such as an unavailable model, spends no turn) |
| `max_tokens_total` | integer | no | tokens for the whole task; default 50 000 when tools are bound |
| `budget_usd` | number | no | engine-computed cost for the whole task; fails closed for an unpriced model |
| `retry_backoff_ms` | integer | no | 0–3,600,000 |
| `fallback_models` | string[] | no | up to 3 allowed models tried while the model before is unavailable (§2.6) |
| `files` | map name → CEL | no | files the model reads, each a file reference or a list (§2.6, 1.2) |
| `max_files` | integer | no | 1–20, default 5; only with `files` |
| `on_low_confidence` | nodeId | no | route when `_confidence` is missing or below `confidence_threshold` |
| `on_invalid_output` | nodeId | no | route when the result violates `output_schema` or the completion shape |
| `on_error` | nodeId or `[{code?, then}]` | no | route for a worker-reported BPMN error (optionally per code) or the last failed attempt (`WORK_FAILED`) |
| `on_timeout` | `{after, then}` | no | interrupting timeout of the whole step (§2.6) |
| `next` | nodeId | yes | linear successor |

#### 3.2.1 Tools and tool servers

An agent may only use tools declared by a **tool server**: a project resource
of kind `TOOL_SERVER` (YAML, validated against
`engine/src/main/resources/apl/tool-server-v1.schema.json` on every save).

```yaml
name: crm                      # used in references: crm/<tool>; unique per project
transport: streamable-http     # MCP streamable HTTP; stdio is not supported
url: https://crm-mcp.internal/mcp
credential: crm-token          # name of a project tool credential, never the secret
tools:
  get_customer:  { policy: read }
  create_ticket: { policy: write, idempotency: key }
  refund:        { policy: approval_required, idempotency: none, approvers: [finance] }
```

- `policy` is `read` (no side effects), `write` (side effects, journaled with an
  idempotency key) or `approval_required` (a person approves the exact call
  first). A tool the document does not list is denied.
- `idempotency` is required for `write` and `approval_required`: `key` when the
  server accepts an idempotency key (the worker sends it as the
  `Idempotency-Key` HTTP header and in the call's `_meta.idempotencyKey`),
  `none` when it does not.
- `input_schema_sha256` (optional) pins a tool's input schema: the SHA-256 of
  its canonical (key-sorted) JSON. The worker refuses the tool when the
  server's schema differs. A `none` write
  interrupted by a crash is never re-sent; it opens an incident instead.
- The URL must use `https` (plain `http` only for loopback hosts, or when the
  engine sets `abada.tools.allow-insecure-http=true` for development) and must
  not embed credentials.

On an agent node, `tools:` entries are `<server>/<tool>` or
`{ ref: <server>/<tool>, policy: <policy>, approvers: [<group>, ...] }`
(`ref` plus `policy`, `approvers` or both). A node may **tighten** a policy
(`write` → `approval_required`), never loosen it. `approvers` names the groups
who may approve an `approval_required` tool's calls on this node, replacing the
server's list; an `approval_required` tool with neither is an
`ABADA-APL-TOOL-003` error, and `approvers` on any other policy is an error at
its path. `approval_sla_hours` on the server's tool marks an approval that
waits longer as escalated (`TASK_SLA_BREACHED`); its candidates do not change. Deployment resolves every
reference against the project's tool servers; an unknown server or tool, or a
loosened policy, is an `ABADA-APL-TOOL-002` error at the entry's path. The
resolved bindings (server URL, tool, effective policy, idempotency, approvers,
resource id and revision) are stored with the definition version and delivered
to the worker in the agent descriptor as `toolBindings`. Editing a tool server
later never changes running instances: redeploying makes a new version with the
new bindings (an unchanged source with changed bindings is a new version).

A name without a server (`web_search`, the rc.x form) is refused by a
deployment and by validation with `ABADA-APL-TOOL-001` (an error since 1.1.0;
it was a warning in the release candidates, where the name was only advisory
and never executed). A definition deployed by an earlier release keeps
loading and running unchanged, with the issue reported as a warning.

Tool credentials are managed with `PUT/GET/DELETE
/v1/projects/{projectId}/tool-credentials/{name}` (owners and maintainers
write; responses carry a hint, never the value; every change is recorded in
history with the actor). They are encrypted with `ABADA_ENCRYPTION_KEY` and
issued only to the worker holding the lease of a task bound to the server
(see `external-worker-protocol-v1.md`). The engine itself never connects to a
tool server.

`POST /v1/apl/validate` resolves tools the same way when the request names a
`projectId`.

**Data the agent receives (default-deny).** The locked task carries only the
node's `inputs`, resolved by the engine and keyed by input name. When `inputs`
is omitted, the engine derives them from the prompt's `${path}` placeholders
(for example `${lead.companySize}`). A placeholder that is not a declared input
(or a path inside one) is rejected at deployment, and placeholders must be
variable paths, not expressions. The reference worker never puts workflow data
in the system message: placeholders become `<input name="…"/>` references and
values travel in the user message.

**Output contract (engine-enforced).** On completion the engine checks, in
the completion transaction, that:

1. the worker wrote only `result_variable`;
2. the value matches `output_schema` (JSON Schema 2020-12; a malformed
   schema is rejected at deployment);
3. with `confidence_threshold` above 0, the value is an object whose numeric
   `_confidence` (0–100) meets the threshold. **A missing score fails the
   threshold**, so declare an `output_schema` whenever you set a threshold.

`_confidence` is removed from the stored value. The outcome is `OK`,
`INVALID_OUTPUT` or `LOW_CONFIDENCE`. A rejected result with a matching route
completes the task and follows the route, and the engine writes the
`<node>_outcome` variable (`-` in node ids becomes `_`). For `LOW_CONFIDENCE`
the result is kept under `result_variable` for the reviewer; for
`INVALID_OUTPUT` the raw text is kept in `<node>_raw_output` (at most
16 KB). Without a route, the rejection counts as a failed attempt: retries
are decremented, and at zero the task becomes an incident. Every decision is
recorded in history (`agentOutcome`, `outcomeReason`) without variable values.

Routes are boundaries of the agent (§2.6): a routed outcome leaves the task
directly for its target, recorded as `BOUNDARY_TAKEN`.

Boundary: with no worker deployed, a run pauses in `ACTIVE` at the agent —
this is intentional (agents must not advance BPMN state outside engine
commands).

The reference sidecar, retry/idempotency behavior, OIDC configuration, and
at-least-once boundary are defined in [Agent worker](agent-worker.md).

At runtime the agent worker offers exactly the bound tools to the model, runs
the calls it asks for in order (journaled, writes with a per-step idempotency
key) and stops at the node's limits; a missing tool or a changed pinned schema
(`input_schema_sha256` in the tool server document) ends the attempt with
`TOOL_CONTRACT_MISMATCH`, a limit with `AGENT_BUDGET_EXHAUSTED`. Both are final
and routable through `on_error` by code. See `agent-worker.md` (Tool loop).

#### 3.2.2 Agent evidence and cost

Every model and tool call of an agent is journaled (`agent_steps`). What the
journal keeps of the **payloads** (prompts and model replies, tool arguments
and results) follows the project's evidence policy (`PUT
/v1/projects/{id}/evidence-policy`, owners): `payloads: none | redacted | full`
and `retention_days` (default `redacted`, 30 days). An agent node may make it
stricter, never looser:

```yaml
- id: triage
  type: agent
  evidence: { payloads: none, retention_days: 7 }
```

`redacted` masks credentials (bearer tokens, Authorization headers, key-,
token-, secret- and password-like fields) and the variables declared
`sensitive: true`. Payloads are AES-GCM encrypted; digests (computed from the
full payload), tokens, cost, model, timings and actors are kept with the
instance even after payloads are purged. Payloads are read with `GET
.../instances/{id}/agent-steps/{stepId}/payloads` by members holding the
`abada-evidence-reader` role (not implied by administration); every read is
recorded as `EVIDENCE_READ`.

Cost is computed by the engine, never reported by a worker: tokens times the
model price in effect at the time of the call (`/v1/model-prices`, effective-
dated, USD per million tokens). A call with tokens but no price is
**unpriced** (cost unknown, never 0). Instances carry `agentCost` (USD, tokens,
`includesUnpriced`).

#### 3.2.4 Agent review

`reviewed_by: { node, accept }` names the `human-input` node that checks the
agent's output and the outcome that keeps it. It is metadata for the Insight
loop (override rate, confidence calibration) and changes no routing. The node
must exist, declare `outcomes`, be reachable from the agent and have `accept`
among them; otherwise deployment fails with `ABADA-APL-REVIEW-001` at
`/flow/nodes/<i>/reviewed_by`.

#### 3.2.3 Agent delegation

An agent may start another process of the project as a governed child, when
its node declares it:

```yaml
- id: triage
  type: agent
  model: gemini-3.6-flash
  prompt: "Handle the refund request for ${order}"
  delegates:
    - process: refund_payout
      description: Pay a refund out to the customer
      outputs: [payout_id]
    - { process: large_payout, outputs: [payout_id], approval: required, approvers: [finance] }
  next: done
```

- Each delegate becomes an engine-provided tool `delegate:<process>` in the
  agent's loop (the worker offers it as `delegate__<process>`), with the
  child's declared `metadata.variables` as its input schema.
- The child version is pinned when this process is deployed (as for
  `call-process`, §3.15): a delegate to an undeployed process, or an output
  the child does not declare, is an `ABADA-APL-CALL-001` error. `outputs`
  names the child variables the agent reads back; nothing else returns.
- `approval: required` needs `approvers` (else `ABADA-APL-TOOL-003`): a person
  in those groups approves each delegation, with its exact inputs, before the
  child starts (§3.2.1 approvals). `max_depth` tightens the global nesting
  limit (`abada.call-process.max-depth`, default 4). At most 8 delegates; a
  process may not delegate to itself.
- At runtime the engine checks the target is declared, the inputs fit the
  child's declared variables and the nesting stays within the limit, then
  starts the child with the agent's identity (node, model, prompt version,
  step) as its `startedByAgent` lineage. The agent's work waits without a
  lease and its token stays on the agent node. When the child ends, its
  declared outputs (or its final status when it did not complete) become the
  tool's result and the agent continues. Cancelling the parent, or the agent's
  `on_timeout`, cancels the child.
- No tool server may be named `delegate`.

### 3.3 `engine-task` — standard service task

Compiles to the runtime external service-task primitive on `service`. This is the
"standard service task" primitive: any durable worker topic (system service,
integration, webhook sink). It is the deterministic sibling of `agent`.

```yaml
- id: persist
  type: engine-task
  description: Persist decision record
  service: decision.record
  next: done
```

| Field | Type | Required | Notes |
| --- | --- | --- | --- |
| `service` | string | yes | external task topic |
| `on_error` | nodeId or `[{code?, then}]` | no | route taken when the worker reports a BPMN error (a single target, or per `code` with an optional code-less catch-all) or when the last attempt fails (`WORK_FAILED`). The engine writes `<node>_outcome = 'ERROR'` and `<node>_error_code`. A BPMN error without a matching route still fails the instance; a last failure without one opens a `WORK_FAILED` incident |
| `on_timeout` | `{after, then}` | no | interrupting timeout of the whole step (§2.6) |
| `next` | nodeId | yes | linear successor |

### 3.4 `script` — in-transaction script step

Compiles to the runtime script task, executed by the engine inside the
workflow transaction with all instance variables bound by name plus the
`variables` map. This is the APL form of an embedded Java delegate
(`camunda:class`): synchronous, deterministic server-side work.

```yaml
- id: deriveTier
  type: script
  description: Derive the shipping tier
  format: javascript
  script: |
    variables.put('shippingTier', variables.orderValue >= 100 ? 'premium' : 'standard');
  next: done
```

| Field | Type | Required | Notes |
| --- | --- | --- | --- |
| `script` | string | yes | JavaScript/ECMAScript body; a blank body is rejected at deployment |
| `format` | string | no | engine script engine name; default `javascript` |
| `next` | nodeId | yes | linear successor |

**Operator opt-in.** Script tasks are rejected at deployment unless the
operator sets `ABADA_SCRIPTS_ENABLED=true` (`abada.scripts.enabled`; the dev
profile enables it, production defaults to off). Scripts run in a sandbox:
`--no-java`, a class filter that denies every Java class, no `load`, and no
Java object in scope — variables enter and leave as JSON. Variables are
available by name and through `variables.get/put`; only variables the script
creates or changes are written back, and numbers come back as doubles.
There is no CPU time limit, so keep scripts small; prefer a decision table or
an `engine-task` worker.

Engine semantics: the script runs inside the advance transaction; a throwing
script rolls the whole command back (state, variables, history and outbox
together). Side effects are at-least-once — applications must make external
side effects idempotent, exactly as with embedded Java delegates.

### 3.5 `condition` — exclusive branching

Compiles to the runtime exclusive gateway. Routes through `rules`; the last rule or
the rule with `else` becomes the gateway **default** flow. `next` must not be
set.

```yaml
- id: routing
  type: condition
  description: Route by risk
  rules:
    - if: "${riskLevel == 'LOW'}"
      then: notify
    - else: persist            # else = target node id (string)
      then: persist
```

| Field | Type | Required | Notes |
| --- | --- | --- | --- |
| `rules[].if` | string | no | condition expression (§5); emitted as `bpmn:conditionExpression` |
| `rules[].else` | nodeId | no | **target node id**, not a boolean — marks the default flow |
| `rules[].then` | nodeId | yes | target node id of this branch |

Engine semantics: conditional flows evaluate in order; the default flow is
taken when no condition matches. Studio never emits free-text edge labels as
conditions — only explicit `${...}` expressions are treated as conditions
(`workflowToAPL` guard), keeping deployed gateways deterministic.

### 3.6 `approval-gate` — human validation node

Compiles to the runtime user task with candidate groups from `assignees`.
The engine creates an `AVAILABLE` human task claimable by the listed groups.

```yaml
- id: approvalGate
  type: approval-gate
  description: Senior credit officer sign-off
  assignees: [risk-officers]
  mode: serial
  sla_hours: 24
  next: routing
```

| Field | Type | Required | Notes |
| --- | --- | --- | --- |
| `assignees` | string[] | yes | candidate groups/users |
| `mode` | `serial` \| `parallel` | no | Studio hint (parallel + >1 assignee implies double sign-off) |
| `sla_hours` | number | no | service level: the open task is escalated in place when it passes (§2.6) |
| `escalate_to` | string[] | no | groups added as candidates on escalation; requires `sla_hours` |
| `on_error` | nodeId or `[{code?, then}]` | no | route when the task is failed (`WORK_FAILED`) |
| `on_timeout` | `{after, then}` | no | interrupting timeout: the task is cancelled and the flow continues at `then` |
| `outcomes` | map of `{next, comment}` | no | review decisions, each with its own exit (§2.7); replaces `next` |
| `next` | nodeId | yes, unless `outcomes` | linear successor |

Engine behavior: task name = `description` (the Studio Run panel matches this),
assignment follows the Abada assignment semantics (`direct`/`claim`, see
`docs/bpmn/assignment-semantics.md`), and completing the task advances the
instance in-transaction.

### 3.7 `decision-table` — native deterministic decision table

Compiles to the native deterministic decision-table primitive. Full contract in §4.

```yaml
- id: creditRules
  type: decision-table
  description: Credit risk classification
  decisionKey: DMN_CREDIT_V1
  hitPolicy: FIRST
  inputs:
    score: "${applicant.creditScore}"
    income: "${applicant.annualIncome}"
  rules:
    - when: "score >= 750 and income >= 60000"
      then: { riskLevel: LOW, autoApprove: true }
    - otherwise: true
      then: { riskLevel: HIGH, autoApprove: false }
  next: approvalGate
```

| Field | Type | Required | Notes |
| --- | --- | --- | --- |
| `decisionKey` | string | no | stable audit key; defaults to `DMN_<NODE_ID>` |
| `hitPolicy` | `FIRST` \| `UNIQUE` \| `COLLECT` | no | default `FIRST`; engine rejects others |
| `inputs` | array \| map | no | input declarations (name + `${...}` expr) |
| `rules` | array | yes | ordered rules; see §4.2 |
| `next` | nodeId | yes | linear successor |

### 3.8 `parallel` — fork / join gateway

Compiles to the runtime parallel gateway. A `parallel` node is a **fork** when
it declares `branches` (one token per branch, created unconditionally) and a
**join** when several upstream nodes converge on it via their `next` and it
continues along its single `next` successor. `branches` and `next` are
mutually exclusive.

```yaml
- id: fanout
  type: parallel
  description: Run credit and fraud checks concurrently
  branches:
    - creditDesk
    - fraudDesk
- id: rejoin               # join: creditDesk and fraudDesk both point here
  type: parallel
  next: archive
```

| Field | Type | Required | Notes |
| --- | --- | --- | --- |
| `branches` | nodeId[] | fork | ≥2 distinct declared targets; each gets an unconditional flow |
| `next` | nodeId | join | single successor after all incoming tokens arrive |

Engine semantics: a fork emits one token per branch and records the expected
join token count; the join blocks token passage until every upstream branch
arrives. Join token bookkeeping (`joinExpectedTokens` / `joinArrivedTokens`)
persists with the instance and survives restart. Studio draws the fork's
branches as plain outgoing edges; conditions are never attached to parallel
flows.

### 3.9 `event-gateway` — competing-event gateway

Compiles to the runtime event-based gateway. An `event-gateway` node declares
an inline `events` list of **≥2 competing catch children** (message-catch,
timer or signal). The gateway forks one durable wait state per child; the
**first child to fire wins** and the engine cancels every sibling wait state
(subscription, timer job and token) in the same transaction, so a late loser
can never produce a duplicate transition. Pending races persist and survive
restart. `next` must not be set — the gateway routes exclusively through its
`events`.

```yaml
- id: eventRace
  type: event-gateway
  description: FastTrack or timeout
  events:
    - type: message-catch
      description: Fast-track the review
      message: FastTrackMessage
      next: rejoin
    - type: timer
      description: Escalate after an hour
      duration: PT1H
      next: rejoin
```

| Field | Type | Required | Notes |
| --- | --- | --- | --- |
| `events[]` | array | yes | ≥2 competing catch children |
| `events[].type` | `message-catch` \| `timer` \| `signal` | yes | the competing wait type |
| `events[].message` | string | message-catch | message name, correlated against `correlationKey` |
| `events[].duration` | string | timer | ISO-8601 duration; validated with `Duration.parse` at deploy |
| `events[].signal` | string | signal | broadcast signal name |
| `events[].next` | nodeId | yes | sole successor when this child wins |

Engine semantics: each child compiles to an intermediate catch event wired from
an `eventBasedGateway`; all children are active wait tokens until one fires.
The winning child's `next` advances the instance and the losing wait states are
cancelled atomically with that advancement (sibling message/signal
subscriptions are consumed, sibling timer jobs become `CANCELLED` and sibling
tokens leave the active set). A downstream join counts an event gateway as one
logical stream no matter how many of its children converge on the join.

### 3.10 `inclusive` — inclusive fork / join gateway

Compiles to the runtime inclusive gateway. An `inclusive` node is a **fork**
when it declares `rules`: **every** matching `if` rule fires (zero or more
tokens). An explicit `else` rule is the only way to declare a default flow —
when no rule matches and no `else` exists, the command fails loudly and rolls
back, exactly like a BPMN inclusive gateway without a `default` flow. A
**join** is an `inclusive` node on which several upstream nodes converge via
their `next` and which continues along its single `next` successor.

```yaml
- id: route
  type: inclusive
  description: Route by path
  rules:
    - if: "${path == 'C' || path == 'CD'}"
      then: taskC
    - if: "${path == 'D' || path == 'CD'}"
      then: taskD
- id: rejoin            # join: taskC and taskD both route here
  type: inclusive
  next: archive
```

| Field | Type | Required | Notes |
| --- | --- | --- | --- |
| `rules[].if` | string | fork | condition expression (§5); every matching rule fires |
| `rules[].else` | nodeId | fork | **target node id**; the only default form — fires when no rule matches |
| `rules[].then` | nodeId | fork | target node id of this branch |
| `next` | nodeId | join | single successor after all expected tokens arrive |

Engine semantics: the inclusive join waits for as many tokens as the fork
actually spawned (`chooseInclusive`), not for every upstream edge — partial
matches join correctly. Join token bookkeeping persists with the instance and
survives restart.

### 3.11 `message-catch` — message subscription node

Compiles to a message intermediate catch event. The instance suspends on a
durable subscription and resumes only when a message with this name is
correlated against the instance variable `correlationKey` — identical
semantics to the BPMN message catch (the runtime correlation contract is
documented in `runtime-semantics.md`).

```yaml
- id: catchFastTrack
  type: message-catch
  description: Wait for the fast-track message
  message: FastTrackMessage
  next: done
```

| Field | Type | Required | Notes |
| --- | --- | --- | --- |
| `message` | string | yes | message name the runtime matches during correlation |
| `next` | nodeId | yes | sole successor after correlation |

Engine semantics: on arrival the runtime registers the suspension in the same
transaction as the waiting token (restart-safe); correlation resumes the
instance inside the mutating command transaction and any failure rolls the
instance back to waiting.

### 3.12 `timer` — duration timer node

Compiles to a timer intermediate catch event with a duration definition. The
instance suspends and the durable job scheduler resumes it once the ISO-8601
duration has elapsed.

```yaml
- id: catchTimeout
  type: timer
  description: Wait one hour
  duration: PT1H
  next: done
```

| Field | Type | Required | Notes |
| --- | --- | --- | --- |
| `duration` | string | yes | ISO-8601 duration (`PT1H`); validated with `Duration.parse` at deploy time |
| `next` | nodeId | yes | sole successor after the timer fires |

Engine semantics: the timer is scheduled as a durable job in the same
transaction as the suspension; on expiry the job command advances the process
with the usual optimistic-lock and rollback guarantees.

### 3.13 `signal` — broadcast signal node

Compiles to a signal intermediate catch event. The instance suspends on a
durable subscription and resumes when a signal with this name is broadcast —
one broadcast resumes every waiting instance subscribed to that name.

```yaml
- id: catchGo
  type: signal
  description: Wait for the go signal
  signal: proceed
  next: done
```

| Field | Type | Required | Notes |
| --- | --- | --- | --- |
| `signal` | string | yes | signal name the runtime matches during broadcast |
| `next` | nodeId | yes | sole successor after the signal fires |

### 3.14 `end` — terminal node

Compiles to the runtime end-event primitive. Completes the instance when the last token
arrives.

```yaml
- id: done
  type: end
  description: Onboarding concluded
```

### 3.15 `call-process` — governed child process

Parks the token while a child instance of `process` (same project) runs, then
continues with only the mapped `outputs`. Deployment pins the child to its
latest version (stored with this version as `call_targets`) and refuses an
unknown key (`ABADA-APL-CALL-001`), a call to the process itself, no
`outputs`, or an input the child does not declare in `metadata.variables`.
At runtime the inputs are evaluated in the parent's command and checked
against the child's declared types; the child is created in the same
transaction, with lineage (`parentInstanceId`, `rootInstanceId`, depth). See
`apl-node-reference.md` §4.4a for the fields and `runtime-semantics.md` for the
lifecycle.

```yaml
- id: fraud_check
  type: call-process
  process: fraud_check
  inputs: { case_id: "${case_id}" }
  outputs: { fraud_verdict: verdict }
  on_error: manual_review
  next: decide
```

---

## 4. Native Decision Tables (ADR-002 Integration)

The `decision-table` node is the YAML surface of the native
`abada:decisionTable` extension executed in-transaction — the deterministic
wall constraining agents. This section is the ADR-002 contract expressed in
APL.

### 3.16 `for-each` — a governed child per item

`for-each` runs the child of a [`call-process`](#315-call-process--governed-child-process) once per item of a
list (`items`), `max_parallel` at a time, and writes one result per item, in order, to `results`. `max_items`,
`item_input` and `results` are required and the list is never unbounded: it is capped by `max_items` (at most
1000) and by the engine's own `abada.for-each.max-items`. An item that fails does not stop the others; the node's
`on_error` is taken once, after every item has settled, with the code `FOR_EACH_ITEM_FAILED`. Field reference:
[`for-each` in the node reference](apl-node-reference.md#44b-for-each--for-each).

### 4.1 Compiled XML shape

```yaml
# APL                                # compiled BPMN (abada namespace)
decisionKey: DMN_CREDIT_V1   ───►    <abada:decisionTable decisionKey="DMN_CREDIT_V1" hitPolicy="FIRST">
hitPolicy: FIRST
inputs:                              <abada:input name="score" expr="${applicant.creditScore}" />
  score: "${applicant.creditScore}"
rules:                               <abada:rule when="score >= 750 and income >= 60000">
  - when: "score >= 750 and income >= 60000"
    then: { riskLevel: LOW }            <abada:output name="riskLevel" value="LOW" />
  - otherwise: true
    then: { riskLevel: HIGH }           <abada:rule otherwise="true"> ...
```

The `abada` namespace (`https://abada.io/schema/bpmn`) is declared on the
`bpmn:definitions` root. Output values are typed in APL (string | number |
boolean) and serialized as strings; the engine coerces `true`/`false`, integers
and decimals back to typed values at parse time.

### 4.2 Rules

A rule is evaluated against the **resolved input names** (not raw variable
paths):

```yaml
rules:
  - when: "score >= 750 and income >= 60000"   # condition over input names
    then: { riskLevel: LOW, autoApprove: true }  # typed outputs
  - otherwise: true
    then: { riskLevel: HIGH, autoApprove: false }
```

- `when` — a CEL condition over the input names (§5).
  Optional if `otherwise` is set.
- `otherwise` — the explicit fallback. Accepted as the flattened form above or
  the wrapper `otherwise: { then: {...} }`.
- `then` — a mapping of output **name → value** (`APLValue`: string | number |
  boolean).

### 4.3 Hit policies

| Policy | Behavior |
| --- | --- |
| `FIRST` (default) | first matching rule (in model order) wins |
| `UNIQUE` | exactly one rule may match; more than one **fails the command** |
| `COLLECT` | outputs of **every** matching rule are merged (later rules override on name collision) |

The engine rejects any other hit policy at deployment
(`ABADA-BPMN-EXTENSION-001`). The Studio property inspector offers exactly
these three.

### 4.4 Mandatory `otherwise` and failure semantics

- When no rule matches and an `otherwise` rule exists, the `otherwise` rule
  applies.
- When no rule matches and **no** `otherwise` rule exists, evaluation throws,
  the workflow transaction **rolls back** (state, variables, history and
  outbox together), and the start/advance command fails loudly. The engine
  never guesses a decision.
- More than one `otherwise` rule in a table is a deployment error.

### 4.4a Rule checks at deployment

Deployment and `POST /v1/apl/validate` check every rule and report each
problem with `ABADA-APL-VALIDATION-001` at the rule's own path
(`/flow/nodes/<i>/rules/<j>`, or `…/rules/<j>/when`), so an editor can show it
on that rule. Every broken rule of a table is reported at once.

| Check | Why |
| --- | --- |
| A rule that is not the fallback has an empty `when` | It could never match. |
| `when` is not valid CEL | It would fail on every run. |
| `when` reads a name that is not a declared input | Conditions see only the table's inputs, so the name never has a value; the rule fails whenever its result depends on it. |
| A second `otherwise` rule | Only one fallback can apply. |
| Under `UNIQUE`, two rules with the same condition (whitespace ignored) | They always match together, so the table always fails. |

Overlaps between *different* conditions under `UNIQUE` (`score > 600` and
`score > 700`) cannot be decided statically: they remain a run-time failure
of the command, as described in §4.3. Definitions that were deployed before
these checks existed still load and run unchanged.

### 4.5 Transactional execution and audit

- Inputs are resolved from instance variables at evaluation time (`${...}` or
  bare name).
- Outputs are written to **top-level instance variables** inside the same
  transaction that advances the process.
- Every application is recorded as a `DECISION_TABLE_APPLIED` history event
  carrying `decisionKey`, `matchedRuleIndexes`, `inputNames`, `outputNames`
  and `evidenceId` — identifiers only, never values.
- The resolved input values are kept as evidence under the project's evidence
  policy (§3.2.2: `none`, `redacted` or `full`, encrypted,
  purged after `retention_days`). Under `redacted`, variables declared
  `sensitive: true` are masked by name and wherever their value was read
  under another input name. Evidence readers fetch them with `GET
  .../instances/{id}/decisions/{evidenceId}/inputs`; every read is recorded
  as `EVIDENCE_READ`. A node-level `evidence` override does not apply to
  decision tables.
- Because execution is in-transaction, a decision that fails evaluation
  (UNIQUE ambiguity or no-match/no-otherwise) rolls back the entire step —
  this is the property the Studio Run panel proves end-to-end.

---

## 5. Expression Language & Variable Scope

### 5.1 `${...}` template syntax

Variable references and conditions use the `${...}` wrapper, consistent with
the EL conventions of the BPMN ecosystem:

| Context | Example | Semantics |
| --- | --- | --- |
| `decision-table.inputs[].expr` | `${applicant.creditScore}` | resolves the input value from instance variables |
| `condition.rules[].if` | `${riskLevel == 'LOW'}` | boolean gate; `${...}` is unwrapped before evaluation |
| `decision-table.rules[].when` | `score >= 750 and income >= 60000` | evaluated against **resolved input names**, so no `${...}` needed (both accepted) |

### 5.2 Evaluator semantics (engine)

Conditions, decision-table rules and decision-table input expressions are
evaluated with **CEL** (the [Common Expression Language](https://github.com/google/cel-spec)),
which is non-Turing-complete, side-effect free and cannot reach the JVM
(`WorkflowExpressions`):

- `${...}` wrappers are unwrapped; `and`, `or`, `eq`, `ne` are rewritten to
  `&&`, `||`, `==`, `!=` outside string literals, so rule authors can write
  either style.
- Supported: comparisons, `&&`, `||`, `!`, arithmetic, `'single'` or
  `"double"` quoted strings, `in`, `size()`, dotted access into nested maps
  (`applicant.creditScore`), `has(applicant.creditScore)` for optional fields,
  and list macros such as `tags.exists(t, t == 'vip')`. Integers and decimals
  compare with each other (`score >= 750` works for `780.5`).
- Not supported: JavaScript or Java syntax (functions, `===`, assignments,
  `Java.type`, method calls on Java objects). Such expressions are rejected
  **at deployment** with `ABADA-APL-VALIDATION-001` (APL) or
  `ABADA-BPMN-EXTENSION-001` (BPMN), naming the node.
- **Failures are loud.** A referenced variable that does not exist, a missing
  map key, a type mismatch, or a condition that does not return a boolean
  raises `ABADA-RUNTIME-EXPRESSION-001`: the command rolls back and the API
  answers HTTP 422 `EXPRESSION_EVALUATION_FAILED` with the node id and the
  missing variable name (never variable values). Test optional data
  explicitly, e.g. `has(order.discountCode) && order.discountCode != ''`.
- A decision-table input that is a plain path (`${applicant.creditScore}`)
  is read directly and keeps its type; an absent path resolves to `null`.
  A rule that then compares `null` with a number fails loudly; a table with
  no matching rule and no `otherwise` still fails loudly per §4.4.
- `abada expressions check <file-or-directory>` lists expressions in APL or
  BPMN files that do not compile as CEL, before an upgrade.

### 5.3 Variable scope

- **Instance-level scope only.** All variables live in one top-level map per
  instance; there is no node-local scope today.
- The instance start payload provides the initial map (`{ applicant: {...},
  loan: {...} }` in Studio's Run panel).
- Decision outputs are written at the top level (`riskLevel`, `autoApprove`),
  so downstream conditions reference them directly (`${riskLevel == 'LOW'}`).
- Nested access uses dot paths (`applicant.creditScore`); array indexing is
  not part of the current subset.
- Declaring `metadata.variables` (§2.1) turns on a static check: every
  top-level identifier an expression reads must be declared or written by an
  upstream node, otherwise deployment returns an `ABADA-APL-VARIABLE-001`
  warning naming the identifier and node (§6.1). Without declarations the
  check is skipped, because the start payload is unknown.

### 5.4 Studio-side convention

`deriveDefaultPayload` (Studio `lib/run/liveRun.ts`) parses `${order.jurisdiction}`
into `payload.order.jurisdiction` for the Run panel editor — the same path
semantics the engine resolves, keeping the authoring and runtime views
consistent.

---

## 6. Validation, Compilation & Error Codes

The engine is the only APL validator. Studio checks YAML syntax locally and
sends everything else to the engine, which validates a draft exactly as it
deploys it. Both AI-authored candidates and deployment sources are parsed
directly as APL; neither path requires an XML round-trip.

### 6.1 The APL contract endpoints

| Endpoint | Purpose |
| --- | --- |
| `GET /api/v1/apl/schema` | The APL v1 JSON Schema this engine accepts, with `$defs.agentModel.enum` set to the configured `abada.agent.allowed-models` and an `x-abada-runtime` block (`scriptsEnabled`, `schemaViolations`, `maxSourceBytes`, `allowedAgentModels`). Supports `ETag` / `If-None-Match`. Studio's types are generated from the same file (`npm run generate:apl-types`). |
| `POST /api/v1/apl/validate` | Body `{ "source": "<yaml>" }`. Runs the deployment pipeline (schema → `AplParser` → CEL and execution policy → variable check) without persisting anything and returns `{ valid, processKey, issues[], kind, entityTypeKey }` (`kind` is `PROCESS`; a source declaring `kind: EntityType` is validated as an Entity Type, see [`entity-types.md`](entity-types.md)). Each issue has `code`, `severity`, `message`, `path` (JSON Pointer such as `/flow/nodes/3/temperature`), `elementId` and `suggestedResolution`. |

Every error in every node is reported, not only the first one. A document is
`valid` when it has no `ERROR` issue; warnings never block validation or
deployment.

| Code | Severity | Meaning |
| --- | --- | --- |
| `ABADA-APL-VALIDATION-001` | ERROR | Semantic rejection by `AplParser` (see §6.2) |
| `ABADA-APL-SCHEMA-001` | WARNING | The document violates the JSON Schema: an unknown field (often a typo such as `confidence_treshold`), a wrong value type (`temperature: hot`, previously defaulted silently) or an out-of-range value |
| `ABADA-APL-VARIABLE-001` | WARNING | An expression reads an identifier that is neither declared in `metadata.variables` nor written by an upstream node (checked only when `metadata.variables` is declared); or a decision-table `when` rule reads something that is not one of the table's inputs (always checked) |

An identifier is *written upstream* when an ancestor node in the graph writes
it: an agent's `result_variable` (default `<id>_result`), `<id>_outcome`,
`<id>_error_code` and `<id>_raw_output`; an engine-task's or human task's
`<id>_outcome` and `<id>_error_code`; or a decision-table output. `correlationKey` is always
available.

**Strictness policy.** In the 1.1.0-rc line, schema violations are warnings so
existing documents keep deploying. They become deployment errors at 1.1.0.

### 6.2 Engine deployment-time validation

Deploying native YAML (`POST /v1/processes/deploy`) runs source detection then
strict `AplParser` validation before the executable graph is persisted. The
deployment response carries the §6.1 warnings (`compatibilityReport.issues`
for `/v1/processes/deploy`, `validationIssues` for a project document deploy).
Backward-compatible BPMN input follows the XML compatibility and structural
validation path. Failures abort the deployment transaction.

| Error code | Meaning | Triggered by |
| --- | --- | --- |
| `ABADA-BPMN-XML-001` | XML security / input limits | > 10 MiB deployment; insecure XML |
| `ABADA-BPMN-EXTENSION-001` | unsupported extension | unknown `abada:*` element; unsupported `camunda:*` directive (severity depends on `strict`); disabled compatibility profile; `businessRuleTask` **without** `abada:decisionTable`; decision-table violations (§6.3) |
| `ABADA-BPMN-PROFILE-001` | unknown compatibility profile | unrecognized profile name |
| `ABADA-BPMN-ASSIGNMENT-001..004` | assignment conflicts | conflicting/invalid assignee, candidate user/group |
| `ABADA-BPMN-MIGRATION-001` | uncertain migration | explicit migration when semantics cannot be preserved |
| `ABADA-FORM-001` | task form refused | a human node's `formKey` resolves to a FORM resource that is not valid JSON, uses an unknown type, breaks a rule or layout constraint, has a non-portable `pattern` or a `visible_when` outside the portable subset (§2.9) |
| `ABADA-APL-VALIDATION-001` | native APL rejection | unsupported node type, broken `next`/`rules.then`/`branches` targets, `branches`+`next` combination, a cycle without a loop bound (§2.3), non-webhook entry, an expression that is not valid CEL, a script task while scripts are disabled, invalid `outcomes` (count, name, target, comment rule, or `outcomes` together with `next`), invalid agent `routes` (count, name, target, description, a `when` that is not valid CEL, `routes` together with `next`, or an `output_schema` that is not an object or declares `route`), an agent model or fallback model outside `abada.agent.allowed-models`, a boundary on a node type that cannot have one, an `on_timeout.after` outside `PT1S`–`P365D`, `escalate_to` without `sla_hours`, invalid or duplicate `metadata.variables` |

The `strict` parse option escalates vendor-directive warnings to errors;
`strict=false` (Studio default) accepts harmless metadata extensions while
still rejecting execution-relevant directives.

### 6.3 Decision-table validation rules (deployment)

| Rule | Violation → |
| --- | --- |
| at most one `abada:decisionTable` per business rule task | `ABADA-BPMN-EXTENSION-001` |
| hit policy ∈ {FIRST, UNIQUE, COLLECT} | `ABADA-BPMN-EXTENSION-001` |
| at least one rule; every non-`otherwise` rule has `when` | `ABADA-BPMN-EXTENSION-001` |
| at most one `otherwise` rule | `ABADA-BPMN-EXTENSION-001` |
| every input and output has a non-blank `name` | `ABADA-BPMN-EXTENSION-001` |
| output values coercible (boolean / number / string) | value kept as string when not coercible |

### 6.4 Runtime failure modes (fail loudly)

| Situation | Behavior |
| --- | --- |
| `UNIQUE` hit policy, >1 rule matched | `ProcessEngineException`; mutation command rolls back |
| no rule matched and no `otherwise` | `ProcessEngineException`; mutation command rolls back |
| condition or rule expression cannot be evaluated (missing variable, type mismatch, non-boolean) | `ExpressionEvaluationException` (`ABADA-RUNTIME-EXPRESSION-001`, HTTP 422); mutation command rolls back |
| task work fails its last attempt, or a user task is failed, with no `on_error` catching `WORK_FAILED` | `WORK_FAILED` incident; the token waits for an operator retry (optionally on another allowed model) or cancel |

---

## 7. Complete Production Example

The canonical example is stored at `examples/apl/kyc-onboarding.apl.yaml` and
is verified through the native Studio and engine parsers
(`parseAPLYaml → workflow graph → AplParser`).

It demonstrates: a webhook trigger, an LLM extraction agent (advice), a native
credit decision table (law), a human approval gate, a risk-based condition
gateway, two standard service tasks, and the honest observability story
(engine-layer tracing; APL carries no per-node telemetry fields today).

```yaml
# ═══════════════════════════════════════════════════════════════════════════
# KYC Onboarding — Abada Process Language (abada.io/v1)
# Authoring: Abada Studio · Deployment: native APL YAML (strict validation)
#
# Observability note: APL declares no per-node telemetry fields today.
# Tracing is engine-layer: the engine opens a span per command, propagates
# `traceparent` onto external tasks, and audits decision applications as
# DECISION_TABLE_APPLIED history records. The Studio passes its Keycloak
# identity so audit trails record the real actor.
# ═══════════════════════════════════════════════════════════════════════════
version: abada.io/v1

metadata:
  name: kyc_onboarding_v1        # → process key "kyc_onboarding_v1"
  owner: risk-team               # authoring metadata (not executed)
  category: finance

flow:
  entry: onStart

  nodes:
    # ── 1. Trigger ────────────────────────────────────────────────────────
    - id: onStart
      type: webhook
      description: Loan application received
      next: extractAgent

    # ── 2. Agent (probabilistic "advice") ─────────────────────────────────
    # Durable external task on abada:agent; an external worker must
    # complete it. Never advances BPMN state outside engine commands.
    - id: extractAgent
      type: agent
      description: Extract structured application data
      model: gemini-3.6-flash
      prompt: |
        Extract {income, creditScore, requestedAmount} from the application payload.
        Return strict JSON only, keyed exactly as requested.
      tools:
        - Database Query
      confidence_threshold: 85
      next: creditRules

    # ── 3. Deterministic "law" (ADR-002) ──────────────────────────────────
    # Native decision table: executed by the engine IN-TRANSACTION. The
    # outputs below become top-level instance variables, proven by the
    # Studio Run panel (DECISION OUTPUTS · APPLIED IN-TRANSACTION).
    - id: creditRules
      type: decision-table
      description: Credit risk classification
      decisionKey: DMN_CREDIT_V1
      hitPolicy: FIRST
      inputs:                                   # map form → abada:input
        score: "${applicant.creditScore}"
        income: "${applicant.annualIncome}"
      rules:
        - when: "score >= 750 and income >= 60000"
          then: { riskLevel: LOW, autoApprove: true }
        - when: "score >= 600 and income >= 40000"
          then: { riskLevel: MEDIUM, autoApprove: false }
        - otherwise: true                       # mandatory fallback — no rule
          then: { riskLevel: HIGH, autoApprove: false }   # matched → HIGH,
      next: approvalGate                        # never a silent guess

    # ── 4. Human approval gate ────────────────────────────────────────────
    # Compiled to userTask with candidateGroups; task name = description.
    - id: approvalGate
      type: approval-gate
      description: Senior credit officer sign-off
      assignees: [risk-officers]
      mode: serial
      sla_hours: 24
      next: routing

    # ── 5. Exclusive gateway ──────────────────────────────────────────────
    # `else` is a TARGET NODE ID (string), marking the default flow.
    - id: routing
      type: condition
      description: Route by risk
      rules:
        - if: "${riskLevel == 'LOW'}"
          then: notify
        - else: fraudScreen
          then: fraudScreen

    # ── 6. Standard service tasks (deterministic workers) ─────────────────
    - id: notify
      type: engine-task
      description: Notify decision webhook
      service: notification.sink
      next: done

    - id: fraudScreen
      type: agent
      description: Deep fraud screening
      model: gemini-3.6-flash
      prompt: Screen the applicant for identity-fraud signals; return PASS or FAIL.
      confidence_threshold: 90
      next: persist

    - id: persist
      type: engine-task
      description: Persist decision record
      service: decision.record
      next: done

    # ── 7. Terminal ───────────────────────────────────────────────────────
    - id: done
      type: end
      description: Onboarding concluded
```

### 7.1 Intended execution trace

```
start (payload: { applicant: { creditScore, annualIncome }, loan: {...} })
  → extractAgent (external abada:agent worker)
  → creditRules  (in-transaction: riskLevel + autoApprove written, DECISION_TABLE_APPLIED audit)
  → approvalGate (human task, AVAILABLE, assignee group risk-officers)
  → routing      (${riskLevel == 'LOW'} → notify; otherwise default → fraudScreen)
  → notify | (fraudScreen → persist)   → done (instance COMPLETED)
```

Start payload example (Studio Run panel derives this from the input
expressions):

```json
{
  "applicant": { "creditScore": 780, "annualIncome": 95000 },
  "loan": { "requestedAmount": 250000 }
}
```

### 7.2 Round-trip verification

The **kitchen-sink gate** is a committed Studio check
(`studio/scripts/kitchen-sink-roundtrip.mts`, run by `npm run verify:kitchen-sink`
as part of `npm run build` in `studio/`): the kitchen-sink document
(`docs/features/kitchen-sink-process.md`) must survive both directions — the
hand-authored APL fixture (`engine/src/test/resources/apl/kitchen-sink.apl.yaml`)
compiles to BPMN and transpiles back losslessly (entry, node ids, types and
routing), and the legacy BPMN fixture transpiles to APL with the same shape
(event gateway children inline, `camunda:class` delegate as a script node,
inclusive C/D routes, external `kitchen-sink-topic` task).

Ad-hoc verification of another document requires a Studio install
(`cd studio && npm ci`). The script must live **inside `studio/`** so the
relative `./src/...` imports resolve:

```bash
cd studio
cat > ./apl-check.mts <<'EOF'
import * as fs from 'node:fs';
import { parseAPLYaml, stringifyAPLYaml } from './src/lib/apl/parser';
import { compileAPLToBPMN } from './src/lib/bpmn/compiler';
import { transpileBPMNToAPL } from './src/lib/bpmn/transpiler';
const yaml = fs.readFileSync('../examples/apl/kyc-onboarding.apl.yaml', 'utf8');
const doc = parseAPLYaml(yaml);
const xml = compileAPLToBPMN(doc);
console.log('compiled bytes:', xml.length);
console.log('has decisionTable:', xml.includes('abada:decisionTable'));
console.log('has otherwise:', xml.includes('otherwise="true"'));
const back = transpileBPMNToAPL(xml);
console.log('round-trip nodes:', back.flow.nodes.length, '| entry:', back.flow.entry);
EOF
npx --yes tsx ./apl-check.mts && rm -f ./apl-check.mts
```

Expected output: `compiled bytes: …`, `has decisionTable: true`,
`has otherwise: true`, `round-trip nodes: 9 | entry: onStart`.

This exact script (with additional fidelity assertions — node types, `next`
wiring, `decisionKey`, `hitPolicy`, rule count, `otherwise`, condition rules
and agent prompt survival) was run against the real toolchain during the
authoring of this specification and passed every check.
