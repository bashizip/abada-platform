# Entity Types (Business Entities, B1)

Status: **engine side of B1 implemented** (resource kind, schema, rules,
validation). Processes cannot use Entity Types yet: creating and sealing
entities is B2, attaching them is B3, change requests are B4
([ADR-004](../adr/ADR-004-business-entities.md),
[task specifications](../development/business-entities-task-specs.md)).
Nothing in this page changes how existing processes deploy or run.

An **Entity Type** declares a family of Business Entities: typed fields with a
classification, how the business key is built, which processes may change an
entity and how many approvals a change needs, and retention.

## Where it lives

An Entity Type is a project resource of kind `ENTITY_TYPE`, a YAML file named
`<key>.entity.yaml` by convention, stored under `resources/` so the six locked
root folders and the Git sync layout do not change.

```http
POST /v1/projects/{projectId}/resources
{ "name": "customer_kyc.entity.yaml", "folderId": "<resources folder id>",
  "kind": "ENTITY_TYPE", "contentType": "application/yaml", "contentBase64": "..." }
```

The engine validates the document on every create and replace (`PUT`) and
rejects an invalid one with `400 INVALID_REQUEST`; `details.issues` lists
each problem as `{ path, message }`, `path` being a JSON Pointer into the
document. The type key (`metadata.key`) is unique per project. Other resource
kinds are not affected.

The resource is the editable draft. The immutable, versioned copy that a
deployment pins (table `entity_types`) arrives with B2.

## Document

The JSON Schema is `engine/src/main/resources/apl/entity-type-v1.schema.json`.
Example (`examples/entity-types/customer_kyc.entity.yaml`):

```yaml
version: abada.io/v1
kind: EntityType
metadata:
  key: customer_kyc
  name: Customer KYC file
  owner: compliance
business_key:
  template: "KYC-${country}-${seq:6}"     # or: from_start_input: case_ref
fields:
  - { name: full_name,   type: string, classification: pii, required: true }
  - { name: country,     type: string, required: true, pattern: "^[A-Z]{2}$" }
  - { name: risk_level,  type: enum, enum: [low, medium, high], classification: sensitive }
  - { name: status,      type: string, enum: [active, closed] }
  - { name: id_document, type: file, classification: pii }
change:
  defaults:
    approvals: { min: 1, four_eyes: true }
    sensitive_fields_need: 2
  processes:
    - { key: kyc_address_change, fields: [country] }
    - { key: kyc_risk_review, fields: [risk_level], approvals: { min: 2, four_eyes: true } }
retention: { years: 10, legal_hold: allowed }
```

| Key | Meaning |
| --- | --- |
| `version`, `kind` | `abada.io/v1` and `EntityType`. |
| `metadata.key` | Type key, `^[a-z][a-z0-9_-]{0,127}$`, unique per project. Required. |
| `metadata.name` | Display name. Required. `description` and `owner` are optional. |
| `business_key` | Exactly one of `template` or `from_start_input` (name of the start input carrying the key). |
| `fields` | 1 to 200 fields. |
| `change.defaults` | `approvals.min` (1–10, default 1), `approvals.four_eyes` (default true), `sensitive_fields_need` (default 2, never below `approvals.min`). |
| `change.processes` | Every process allowed to change an entity of this type, each with the top-level `fields` it may change and an optional `approvals` override. A process not listed cannot change the entity. |
| `retention` | `years` (1–100) and `legal_hold` (`allowed` or `not_allowed`). Applied by B5. |

### Fields

| Property | Meaning |
| --- | --- |
| `name` | `^[a-z][a-z0-9_]{0,63}$`, unique among its siblings. |
| `type` | `string`, `number`, `integer`, `boolean`, `date`, `datetime`, `enum`, `object`, `list`, `file`. |
| `required` | Default false. |
| `classification` | `public` (default), `sensitive` or `pii`. |
| `enum` | Allowed values; required for `enum`, allowed on `string`. |
| `pattern`, `min_length`, `max_length` | `string` only; `pattern` must compile. |
| `minimum`, `maximum` | `number` and `integer` only. |
| `fields` | Sub-fields of an `object`. |
| `items` | Item type of a `list` (required): `type`, and `enum` or `fields`; lists of lists are not supported. |
| `label`, `description` | Free text for editors. |

### Business-key template

A template mixes literals (letters, digits, `.`, `_`, `/`, `-`), `${field}`
and at most one `${seq:N}` (a per-type sequence of N digits, 1–12). It needs
at least one placeholder. A `${field}` must name a top-level field that is
`required`, of type `string`, `number`, `integer`, `enum` or `date`, and not
`pii`: a business key is immutable and cannot be erased, so it must not hold
personal data.

## Validation without saving

`POST /v1/apl/validate` validates a source that declares `kind: EntityType`
as an Entity Type (APL documents never carry `kind`, so the dispatch is
unambiguous; APL validation is unchanged):

```json
{ "source": "<yaml>", "projectId": "<optional>", "resourceId": "<optional>" }
```

The response is the usual `{ valid, processKey, issues[] }` plus `kind`
(`PROCESS` or `ENTITY_TYPE`) and `entityTypeKey`. With `projectId`, a key
already used by another Entity Type of the project is an error;
`resourceId` names the resource being edited, whose own key does not count.

| Code | Meaning |
| --- | --- |
| `ABADA-ENTITY-001` | The document breaks the JSON Schema. |
| `ABADA-ENTITY-002` | The document breaks a rule the schema cannot express (duplicate field, unknown field in a change process, business-key template, constraint on the wrong type). |
| `ABADA-ENTITY-003` | Another Entity Type of the project already uses the key. |

## Not yet

- Checks that need deployed processes (every change process exists, the
  mapping of a creating process matches the field types, a field used by a
  deployed process cannot be deleted or retyped) come with B2.
- The graphical Entity Type editor in Studio and the export and import of
  Entity Types through Git sync G1 are the rest of B1.
