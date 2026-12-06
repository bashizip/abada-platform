# ADR-004: Business Entities — versioned, signed results of governed processes

- Status: **Accepted (design); not implemented**
- Date: 2026-12-05
- Target: Business Entities track (B0–B5), after M6; see
  `development/business-entities-task-specs.md`
- Related: ADR-002, ADR-003, `reference/apl-specification.md`,
  `reference/process-files.md`, `reference/runtime-semantics.md`

## Context

A process instance gathers data as it runs: start inputs, human input, agent
results, decision-table outputs, files. Today all of it lives in
`process_instances.variables_json` and stops being a business object when the
instance ends. Abada has no business key: an instance has a technical id
only, and nothing ties several instances to the same customer, contract or
case.

Organisations in Abada's target market (banks, telcos, public sector) need the
opposite: a durable business record that a process creates, that later
processes read or change, and whose every state can be proved to an auditor.
On engines without this concept (Camunda included) teams build it by hand on
the side, with a business key that is only a non-unique string on the
instance.

Most of the building blocks exist: typed `metadata.variables` (E1), immutable
definition versions (E16), the path each token took (S2), encrypted agent
evidence (E11), the review primitive (E5), files with sha256 in RustFS (S9),
the transactional outbox, append-only admin audit (S10) and
`ABADA_ENCRYPTION_KEY`.

## Decision

Abada gains **Business Entities**, an opt-in, additive feature. A process
without an `entity` block behaves exactly as before; no existing table, API
route or APL field changes meaning.

1. **Entity Type.** A project resource of kind `ENTITY_TYPE` (stored under
   `resources/`, so the six locked root folders of V14 and the Git sync G1
   layout do not change). It declares typed fields with a classification
   (`pii`, `sensitive`, `public`), the business-key template, the list of
   processes allowed to change the entity, approval defaults, retention and
   legal hold. Entity Types are versioned and immutable like definitions.
2. **Identity.** Every entity has a technical id (UUID) and a business key,
   unique per project and type, enforced by a database constraint. Both are
   immutable; a business re-keying creates a new entity linked by
   `supersedes`.
3. **Instance and entity are separate.** The instance keeps its execution
   history; the entity keeps the business result. Data enters the entity only
   through an explicit `mapping` (allow-list), never as a copy of
   `variables_json`.
4. **Sealing.** A process in `create` mode seals version 1 at its sealing
   point (`seal_on: end` by default, or an explicit `entity-seal` node), in the
   same transaction as that engine command. A failed or cancelled instance
   creates no entity.
5. **Version content.** `data` (validated fields), `system` (instance,
   definition key and version, deployment id, Git SHA when G2 applies, starter,
   dates, path taken, decisions, approvals, agent model and confidence with
   step ids, files by id and sha256) and `provenance` (per field: node, actor
   kind `human` / `agent` / `rule` / `system`, actor or step id). Evidence and
   file bytes are referenced, never copied.
6. **Integrity.** `entity_versions` is append-only (a PostgreSQL trigger
   rejects `UPDATE` and `DELETE`, written as a Java migration like V43). The
   content is canonicalised (RFC 8785), hashed with SHA-256 and chained to the
   previous version; the chain hash is signed with an Ed25519 installation key
   whose private part is encrypted with `ABADA_ENCRYPTION_KEY`. Every version
   stores its `key_id`; keys rotate; public keys are published. A verify
   endpoint and an offline verifier recompute the chain. External KMS/HSM,
   eIDAS seals and RFC 3161 timestamps are later opt-ins.
7. **Change only through change requests.** There is no direct write route.
   An entity type lists **several** change processes in `change.processes`;
   each may restrict the fields it may touch and override the approval
   policy. A change process runs in `change` mode: it takes the entity's
   change lock (one open change request per entity), works on a copy of the
   head version, produces a JSON Patch (RFC 6902) with a mandatory reason, and
   shows a field-level diff. The requester cannot approve (four-eyes); a
   policy may require a second approver when a `sensitive` field changes. An
   approved patch is committed by an engine command that checks
   `base_version` against the head (optimistic check) and that every touched
   field is allowed for that process. An agent may propose a patch; nothing
   auto-applies.
8. **Attachment.** An entity is attached at instance start (`entity` on the
   start request) or mid-run (`entity-attach` node) in `read` mode (pinned to
   one version, so replay reads the same data) or `change` mode. Every
   attachment is recorded in `entity_links` (lineage instance ↔ version).
9. **Personal data.** `pii` fields are encrypted with a per-entity data key.
   Erasure destroys that key (crypto-shredding); hashes are computed over the
   encrypted content, so the chain stays verifiable. Retention and legal hold
   reuse the purge mechanism of `process_start_inputs`.
10. **Downstream.** Each commit writes `entity.created` or
    `entity.version.committed` to the outbox in the same transaction. Abada is
    the system of record for these entities; other systems subscribe.
11. **Portability and tenancy.** Portable SQL for H2 and PostgreSQL, triggers
    in Java migrations, starting at `V45`; every table carries `project_id` so
    M8 can add `tenant_id`.
12. **Type evolution.** An entity keeps the type version that produced each of
    its versions; a new type version applies from the entity's next version,
    with a declared migration. Entities are never rewritten in bulk.

## Consequences

- Abada can act as the system of record for regulated business files, with
  proof of integrity and origin that does not rely on trusting the server.
- New tables, API routes and APL keys only; no change to existing processes.
- The signing key becomes a critical secret: its backup and rotation are part
  of the operations guide.
- Erasure is cryptographic, not physical, for `pii` fields; non-`pii` fields
  stay readable for the retention period by design.

## Alternatives rejected

- **Business key on the instance only** (Camunda style): not unique, lost with
  the instance, cannot be changed by another process.
- **Mutable entity row with an audit log**: the log can drift from the row and
  proves nothing on its own.
- **One change process per type**: real files change for different reasons
  (address, risk review, closure) with different approvers; one process would
  mix their rules.
- **Full event sourcing of entities**: more moving parts than snapshots plus a
  hash chain, with no added audit value here.
- **External KMS from day one**: contradicts PostgreSQL as the only required
  state store; kept as an option.
