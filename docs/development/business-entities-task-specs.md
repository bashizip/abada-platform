# Business Entities track — task specifications

The tasks of the Business Entities track. The roadmap lists them; this file
holds what each one means. Designed and accepted on 2026-12-05
([ADR-004](../adr/ADR-004-business-entities.md)). The track starts after M6;
B1–B4 ship in 1.3.0, the launch release (decided 2026-12-06); B5 follows the launch.

**Guardrails:** opt-in and additive; a process without an `entity` block
behaves exactly as before; no existing table, route or APL field changes
meaning; upgrade tests from the V44 schema; portable SQL (H2 and PostgreSQL),
PostgreSQL triggers in Java migrations; `project_id` on every table for M8.

---

## Vocabulary

| Term | Meaning in Abada |
| --- | --- |
| Business Entity | The durable business file a process builds: entered data, system data, decisions and evidence references. Like a CMMN *Case File*. |
| Entity Type | The declared schema of a family of entities: fields, business key, change processes, retention. Versioned and immutable. |
| Business key | Human-readable identifier, unique per project and type, immutable. Next to an immutable technical id (UUID). |
| Head version | The current authoritative version (the golden record). |
| Entity version | An immutable snapshot of the whole entity. A change writes version n+1. |
| Sealing | Canonicalise, hash, sign and append version 1 at the end of the creating process. |
| Hash chain | Each version's hash includes the previous one, so any edit or deletion is detectable. |
| Change request | The only way to change an entity: a run of one of the type's change processes, a patch, a diff, an approval, a commit. |
| Four-eyes | The requester of a change cannot approve it. |
| Lineage / provenance | Per field: which node, actor kind and actor produced it; per version: which instances read or changed it. |
| Crypto-shredding | Erasing personal data by destroying its encryption key, without breaking the chain. |

## Entity Type (sketch)

```yaml
version: abada.io/v1
kind: EntityType
metadata:
  key: customer_kyc
  name: Customer KYC file
  owner: compliance
business_key:
  template: "KYC-${country}-${seq:6}"   # or: from_start_input: case_ref
fields:
  - { name: full_name,  type: string, classification: pii, required: true }
  - { name: address,    type: object, classification: pii }
  - { name: country,    type: string, required: true }
  - { name: risk_level, type: string, enum: [low, medium, high], classification: sensitive }
  - { name: status,     type: string, enum: [active, closed] }
  - { name: id_document, type: file, classification: pii }
change:
  defaults:
    approvals: { min: 1, four_eyes: true }
    sensitive_fields_need: 2
  processes:                 # every process allowed to change the entity
    - key: kyc_address_change
      fields: [address, country]
    - key: kyc_risk_review
      fields: [risk_level]
      approvals: { min: 2, four_eyes: true }
    - key: kyc_closure
      fields: [status]
retention: { years: 10, legal_hold: allowed }
```

## Process side (sketch)

```yaml
metadata:
  key: kyc_onboarding
  entity:
    type: customer_kyc
    mode: create             # create | change | read
    seal_on: end
    mapping:
      full_name:   ${applicant.name}
      country:     ${applicant.country}
      risk_level:  ${risk.level}
      id_document: ${files.passport}

flow:
  nodes:
    - id: load_customer
      type: entity-attach
      entity_type: customer_kyc
      key: ${customer_ref}
      mode: read
      result_variable: customer
```

## Tables (B2, from `V46`)

`V45` (B1) only adds `ENTITY_TYPE` to the allowed project resource kinds.

| Table | Role | Key columns |
| --- | --- | --- |
| `entity_types` | Immutable type versions | `project_id`, `type_key`, `version`, `schema_json`, `schema_sha256`, `deployed_by` |
| `entities` | One row per entity, head pointer | `id`, `project_id`, `type_key`, `business_key` (unique per project and type), `status` (ACTIVE, ARCHIVED, ERASED), `head_version`, `open_change_request_id` |
| `entity_versions` | Append-only snapshots | `entity_id`, `version`, `content_enc`, `content_sha256`, `prev_chain_sha256`, `chain_sha256`, `signature`, `key_id`, `type_version`, `source_instance_id`, `change_request_id`, `reason`, `committed_by`, `committed_at`, `valid_from` |
| `entity_change_requests` | Change requests | `id`, `entity_id`, `change_process_key`, `base_version`, `instance_id`, `patch_json`, `reason`, `status` (OPEN, APPROVED, REJECTED, COMMITTED, ABANDONED), `requested_by`, `approved_by` |
| `entity_links` | Lineage instance ↔ version | `entity_id`, `version`, `instance_id`, `activity_id`, `role` (CREATED_BY, READ_BY, CHANGED_BY), `attached_at` |
| `entity_signing_keys` | Signing keys | `key_id`, `public_key`, `private_key_enc`, `status`, `created_at`, `retired_at` |
| `entity_data_keys` | Per-entity data keys | `entity_id`, `dek_enc`, `destroyed_at` |

API v1, additive: `GET /v1/entities?type=&key=`,
`GET /v1/entities/{id}/versions/{n}`, `GET /v1/entities/{id}/diff?from=&to=`,
`GET /v1/entities/{id}/verify`, `POST /v1/entities/{id}/change-requests`
(names one of the type's change processes). No direct write route.

---

## Tasks

| Task | Content | Exit demo |
| --- | --- | --- |
| B0 Decision | ADR-004, this file, roadmap entry | Done 2026-12-05 |
| B1 Entity Types | `ENTITY_TYPE` project resource under `resources/`; validation through `POST /v1/apl/validate`; graphical Entity Type editor in Studio with the YAML side by side or behind a switch (see below); export and import through Git sync G1 | A `customer_kyc` type built in the graphical editor without typing YAML, the YAML pane updating as it is built, then exported and re-imported unchanged |
| B2 Create and seal | `metadata.entity` in `create` mode; mapping checked at deployment (required fields mapped, types match, every listed change process exists); tables from V45; canonicalisation, hash chain, Ed25519 signature, outbox events; read and verify API; Studio entity view (data, per-field provenance, link to the instance) | `kyc-onboarding` ends and produces `KYC-CD-000001` v1, signed; verify passes; a manual SQL edit is detected |
| B3 Attach | `entity` on instance start; `entity-attach` node in `read` mode pinned to a version; `entity_links`; E15 replay reads the same version | A complaint process loads the KYC file by key and the view shows which version it read |
| B4 Change requests | `change.processes` list with allowed fields and per-process approvals; `change` mode; change lock and optimistic `base_version` check; JSON Patch with reason; diff in the human task; four-eyes; agent-proposed patch; commit by engine command; a process not in the list, or a patch touching a field outside its list, is rejected | An agent proposes `risk_level: high` in `kyc_risk_review`, two people approve, v2 appears with its diff; the requester cannot self-approve; `kyc_address_change` cannot touch `risk_level` |
| B5 Compliance | Per-entity data keys for `pii` fields; crypto-shredding; retention and legal hold; evidence export (versions, chain, public keys) and offline verifier; RFC 3161 timestamps and external KMS as options | An entity is erased under GDPR, its chain still verifies, and the export verifies offline |

## B1 — Engine side (done)

`ENTITY_TYPE` project resource kind (`V45`), JSON Schema
`apl/entity-type-v1.schema.json` and the rules it cannot express, checked on
every save; key unique per project; `POST /v1/apl/validate` validates a source
with `kind: EntityType`. Reference: [`entity-types.md`](../reference/entity-types.md).
Still open in B1: the graphical editor below and the G1 export and import.

## B2 — Create and seal, engine side (done)

`metadata.entity` in `create` mode (`ABADA-APL-ENTITY-001`); mapping checked
at deployment against the project's type, which is pinned in `entity_types`
(`ABADA-APL-ENTITY-002`, a listed change process not deployed is the warning
`ABADA-APL-ENTITY-003`); tables in `V46`; sealing in the transaction of the
completing command, RFC 8785 canonical content, SHA-256 hash chain, Ed25519
signature, `pii` fields encrypted with a per-entity data key from the start
(so B5 can shred without changing the hash format); `entity.created` outbox
event without field values; read, verify and public-key API under
`/v1/projects/{projectId}/entities`. Reference:
[`business-entities.md`](../reference/business-entities.md).

Differences from the sketch above, on purpose: the API is project-scoped like
every other runtime route; the content column is `content_json` (with
`content_format`), since only `pii` values inside it are encrypted;
`entity_change_requests` arrives with B4, which is the first task to use it;
`entity_key_sequences` holds the `${seq:N}` counter.

Still open in B2: the Studio entity view; per-field provenance names the
mapping expression and the instance, not yet the node and actor that wrote
each variable (the engine does not track variable writers today).

## B1 — Graphical Entity Type editor

Requested on 2026-12-06. Built like the Form Designer
(`studio/src/features/designer/FormEditor.tsx`): same layout, same undo/redo,
dirty tracking and save flow, same `Segmented` switch.

- **Views.** A switch *Design* / *Code* / *Split*. *Split* shows the
  graphical editor and the YAML side by side; it is the default on wide
  screens, and *Design* with the switch is the default on narrow ones.
- **Design view.** Left: a palette of field types (string, number, boolean,
  date, enum, object, list, file). Middle: the field list, reorderable by
  drag and drop, each row showing name, type, required and a classification
  chip (`pii`, `sensitive`, `public`). Right: the properties of the selected
  field (constraints, enum values, description) or of the type itself.
- **Type-level panels.** Business key builder (template made of fields,
  literals and the sequence, with a live example such as `KYC-CD-000142`);
  change processes (pick processes of the project, tick the fields each may
  change, override approvals); retention and legal hold.
- **Code view.** The `*.entity.yaml` source with syntax highlighting and
  engine validation errors on their lines. Edits in either view update the
  other: a YAML edit that does not parse keeps the last valid model and shows
  the error, it never discards the user's text.
- **Preview.** A sample entity version (`data`, `system`, `provenance`) built
  from the fields, shown in the shared `JsonViewer`, so authors see what a
  sealed version will hold.
- **Safety.** Fields already used by deployed processes cannot be deleted or
  retyped without a new type version; the editor says which processes map
  them. Validation uses `POST /v1/apl/validate`, the same contract as APL.
