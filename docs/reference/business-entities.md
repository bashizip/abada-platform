# Business Entities (B2: create and seal)

Status: **engine side of B2 implemented.** A process in `create` mode seals a
signed, verifiable entity when it completes. Attaching entities to other
processes is B3, change requests are B4, crypto-shredding and offline
verification are B5 ([ADR-004](../adr/ADR-004-business-entities.md),
[task specifications](../development/business-entities-task-specs.md)).
Nothing here changes a process without `metadata.entity`.

## Declaring it in a process

```yaml
version: abada.io/v1
metadata:
  key: kyc_onboarding
  name: KYC onboarding
  entity:
    type: customer_kyc        # an Entity Type of the project (entity-types.md)
    mode: create              # the only mode today
    seal_on: end              # sealed when the instance completes
    mapping:                  # entity field: expression over the instance variables
      full_name: ${applicant.name}
      address:   ${applicant.address}
      country:   ${applicant.country}
      risk_level: ${risk_level}
      status:    ${"active"}
flow: { ... }
```

The mapping is an allow-list: only mapped fields enter the entity, never a
copy of the instance variables. Expressions are CEL, like conditions; a
variable that is absent when the instance completes is an error, as
everywhere else.

## At deployment

| Check | Code |
| --- | --- |
| `type`, `mode`, `seal_on` and `mapping` are well formed; every expression compiles | `ABADA-APL-ENTITY-001` |
| The type exists in the project; every mapped name is a declared top-level field; every required field is mapped; `${variable}` mapped to a field has a compatible declared type (`metadata.variables`); a type whose key comes `from_start_input` names a declared variable when the process declares any | `ABADA-APL-ENTITY-002` |
| A change process listed by the type is not deployed in the project (warning) | `ABADA-APL-ENTITY-003` |

The deployment pins the type: an immutable copy goes to `entity_types` (a
new version only when the document changed) and the binding, with the type
version, is stored with the process version (`process_definitions.entity_binding`).
Editing the Entity Type resource afterwards changes nothing for that process
version; redeploying picks the new type up.

## Sealing

When an instance of that version **completes**, version 1 is sealed in the
same transaction as the command that completed it. A failed or cancelled
instance creates nothing; sealing runs once per instance.

1. Each mapping is evaluated and the values are checked against the pinned
   type: type, `required`, `enum`, `pattern`, lengths, bounds, sub-fields of
   objects (unknown keys refused), list items. Dates become `yyyy-MM-dd`,
   date-times ISO 8601 in UTC, files their reference
   `{fileId, name, contentType, size, sha256}` (never bytes). Integers must
   stay within ±2^53.
2. The business key is built from the template (`${field}` values, literals,
   `${seq:N}` zero-padded from a per-type counter that a rolled-back seal
   gives back) or taken from the start input. It must be unique per project
   and type (database constraint).
3. `pii` fields (a field that is `pii` or contains one) are encrypted with a
   data key of that entity (AES-256-GCM, entity id and field bound as
   associated data); the data key is stored wrapped with `ABADA_ENCRYPTION_KEY`
   in `entity_data_keys`. The stored value is `{"$pii": "<base64>"}`.
4. The content is written, canonicalised and signed (below), and the engine
   inserts `entities`, `entity_versions`, `entity_links` (`CREATED_BY`), an
   `entity.created` outbox event and an `ENTITY_SEALED` history entry.

If a value breaks the type, or the key already exists, the completing command
fails with the reason and rolls back: the task stays open and nothing is
sealed. Fix the data (or the type and redeploy) and complete again.

### Content (`abada.entity.v1`)

```json
{
  "format": "abada.entity.v1",
  "entity": { "id": "…", "type": "customer_kyc", "type_version": 1, "type_sha256": "…",
              "business_key": "KYC-CD-000001", "version": 1 },
  "data": { "country": "CD", "full_name": { "$pii": "…" }, "risk_level": "medium", "status": "active" },
  "system": { "instance_id": "…", "root_instance_id": "…", "process_key": "kyc_onboarding",
              "process_version": 1, "deployment_id": "…", "started_by": "alice",
              "started_at": "…", "ended_at": "…", "sealed_at": "…" },
  "provenance": { "country": { "source": "mapping", "expression": "${applicant.country}",
                               "instance_id": "…" } }
}
```

### Hashes and signature

```text
content_sha256 = SHA-256( JCS(content) )
chain_sha256   = SHA-256( JCS({ "content_sha256", "entity_id", "prev_chain_sha256" (null for v1), "version" }) )
signature      = Ed25519( the 32 bytes of chain_sha256 ), base64
```

JCS is the JSON Canonicalization Scheme, RFC 8785; hashes are lower-case hex.
The hash covers the stored content, `pii` ciphertext included, so erasing a
data key later (B5) leaves the chain verifiable. The signing key is an
Ed25519 installation key created on the first seal; its private part is
stored encrypted with `ABADA_ENCRYPTION_KEY` (the engine logs a warning when
that variable is not set and the public development key protects it). Each
version records the `key_id` that signed it.

### Append-only

On PostgreSQL, triggers refuse `UPDATE` and `DELETE` on `entity_versions`,
`entity_types` and `entity_links`, and `TRUNCATE` on the first two, for every
role including the table owner. Someone who can disable triggers can still
edit a row: verification detects it.

## API

All routes are project-scoped and read-only; there is no direct write route.
Any project member may call them.

| Route | Returns |
| --- | --- |
| `GET /v1/projects/{projectId}/entities?type=&key=&page=&size=` | Entities, newest first: id, type, business key, status, head version, creating instance. |
| `GET /v1/projects/{projectId}/entities/{entityId}` | One entity. |
| `GET /v1/projects/{projectId}/entities/{entityId}/versions/{n}` | The stored content with its hashes, signature and key id. `pii` values are decrypted for members with OPERATOR, MAINTAINER or OWNER; other members see `{"$pii": …}`. |
| `GET /v1/projects/{projectId}/entities/{entityId}/verify` | `{ valid, headVersion, versions[{version, contentIntact, chainIntact, signatureValid, keyId}], problems[] }`, recomputed from what is stored. |
| `GET /v1/projects/{projectId}/entities/signing-keys` | Public keys (X.509 SubjectPublicKeyInfo DER, base64), status and dates. |

The `entity.created` event carries the entity id, type and version, business
key, chain hash, key id, process key and instance id, never field values.

## Not yet

- Studio entity view (data, per-field provenance, link to the instance).
- Per-field provenance names the mapping expression and the instance; the
  node and the actor kind that wrote each variable need variable-writer
  tracking in the engine.
- `read` and `change` modes, `entity-attach` and `entity-seal` nodes (B3, B4).
- Retention, legal hold, crypto-shredding, offline verifier, key rotation
  command (B5).
