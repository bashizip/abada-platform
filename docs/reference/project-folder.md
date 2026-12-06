# Project folder: export and import (Git sync G1)

Status: implemented on `dev` for 1.3.0 (roadmap M6, step G1,
`docs/development/m6-task-specs.md`). Opt-in: a project that never exports or
imports sees no change. No Flyway migration, no new service, and Abada does not
talk to any Git server.

A project can be written out as a folder of plain files and read back. The
folder is meant to live in a Git repository, one project per repository. It is
the source of the processes, not a backup: instances, history, Insight data,
files uploaded in tasks (RustFS), credentials, members and settings are never
written.

## Layout

The folder is the Studio project tree, under the names Studio shows.

```text
my-project/
├── abada.project.yaml   # manifest, written by Studio
├── processes/           # process documents, *.apl.yaml
├── resources/           # JSON schemas, MCP tool servers (TOOL_SERVER), other files
├── forms/               # Form Designer forms, <formKey>.json (FORM)
├── media/
├── agents/
└── tests/
```

- **Processes** are written as their APL source, exactly as saved, with one
  final newline. Studio's serialiser fixes key order and indentation, so
  moving a node on the canvas changes only its `ui: { x, y }` line.
- **Forms** stay separate Form Designer JSON files (`forms/<formKey>.json`),
  written byte for byte. Deployment still pins them (`form_snapshots`).
- **Other resources** are written byte for byte; their kind and content type
  are in the manifest. A tool server's `credential` is only a name; the secret
  stays in `tool_credentials` and is never exported.
- **Archived documents** are written only with `includeArchived=true` and
  marked `archived: true` in the manifest.
- Empty user folders are listed in the manifest, because Git does not keep
  empty folders.

## Manifest

`abada.project.yaml` is written in a fixed order with double-quoted strings:

```yaml
format: "abada-project/v1"
name: "Loans"
description: "Lending processes"
folders:
  - "processes/lending"
documents:
  "processes/lending/loan.apl.yaml":
    key: "loan"
    description: "Loan approval"
    fingerprint: "sha256:…"
resources:
  "forms/approve.json":
    kind: "FORM"
    contentType: "application/json"
    fingerprint: "sha256:…"
```

`name` and `description` are written for reference; import does not rename the
project (that stays an owner action in Studio).

Each `fingerprint` is the SHA-256 of the entry as exported (path, description,
archived flag and APL source for a document; path, kind, content type and bytes
for a resource). It is deterministic, so the same project gives the same
manifest on any installation. It is the base that import compares against.
Editing a form therefore changes two things in a diff: the form file and its
fingerprint line.

## Import rules

Import reads a folder, plans every file, and then either writes everything in
one transaction or nothing.

- **Identity.** A document is matched by its APL `metadata.key`, a resource by
  its path. A new key or path is created; folders are created as needed inside
  the six system folders.
- **Validation.** Every APL file is validated as a save would validate it
  before anything is written; an invalid file refuses the import with its path.
  Two files with the same key are refused.
- **Never overwrite Studio.** For an entry that exists in Studio, import
  compares three fingerprints: the folder's copy, Studio's copy and the base
  in the manifest.

  | Folder vs Studio vs base | Result |
  | --- | --- |
  | folder = Studio | `UNCHANGED` |
  | folder = base, Studio changed | `KEEP_STUDIO`: Studio's copy stays |
  | Studio = base, folder changed | `UPDATE`: saved as a new revision through the usual service, under its revision check |
  | both changed, or no base for an existing entry | `CONFLICT` |

  Any conflict refuses the whole import with `409 CONCURRENT_MODIFICATION`,
  listing every conflicting path in `details.conflicts`. Nothing is written.
- **Additive.** What exists in Studio and not in the folder is left as it is and
  reported in `notInImport`. Import never deletes.
- **Ignored files.** Files outside the six system folders (a repository's
  `README.md`, `.github/`, `LICENSE`), anything under `.git/` or `__MACOSX/`,
  and `.DS_Store` are ignored and listed in `ignored`. A root-level file is
  imported only when the manifest lists it.
- **Paths.** Absolute paths, `..`, backslashes and empty segments are refused.
- **After an import**, export again: the new export is the base for the next
  import. Re-importing an older folder after Studio changed is safe; it only
  reports `KEEP_STUDIO` or conflicts.

A folder made by hand (for example in an editor) needs no manifest: kinds are
inferred (`forms/*.json` is a FORM, other files are generic resources), and
`*.apl.yaml` files are process documents. Without a manifest, an entry that
already exists in Studio with other content is a conflict.

## HTTP API

| Method | Path | Role | Notes |
| --- | --- | --- | --- |
| `GET` | `/api/v1/projects/{projectId}/export?includeArchived=false` | any project member | `application/zip`, `Content-Disposition: attachment; filename="<slug>.zip"` |
| `POST` | `/api/v1/projects/{projectId}/import?dryRun=false` | `MAINTAINER` or `OWNER` | body is the ZIP (`application/zip` or `application/octet-stream`) |

The ZIP is reproducible: entries in path order with one fixed timestamp. On
import, a ZIP whose entries all sit under one top folder holding
`abada.project.yaml` (a repository zipped with its folder) is read from that
folder. Limits: `abada.project-import.max-bytes` (64 MiB unpacked by default,
`413` above) and `abada.project-import.max-entries` (10,000).

The import answer:

```json
{
  "applied": true,
  "entries": [{ "path": "processes/loan.apl.yaml", "type": "DOCUMENT", "action": "UPDATE", "reason": null }],
  "createdFolders": ["processes/lending"],
  "ignored": ["README.md"],
  "notInImport": ["media/old-logo.png"]
}
```

`dryRun=true` returns the same answer with `applied: false` and writes
nothing; conflicts still answer `409`. A successful import is recorded in the
administration audit trail as `project.import` with the counts of created,
updated and unchanged entries.

```bash
# Export, commit, edit, import.
curl -fsS -H "Authorization: Bearer $TOKEN" \
  "$ABADA/api/v1/projects/$PROJECT/export" -o project.zip
unzip -o project.zip -d my-project && git -C my-project add -A && git -C my-project commit -m "Export"
# ... edit, commit ...
(cd my-project && zip -qr ../project.zip . -x '.git/*')
curl -fsS -H "Authorization: Bearer $TOKEN" -H "Content-Type: application/zip" \
  --data-binary @project.zip "$ABADA/api/v1/projects/$PROJECT/import?dryRun=true"
```

## Studio

The **Project** panel header has **Export project folder** (downloads the ZIP)
and **Import project folder**. Import always runs a dry run first and shows
what would be created, updated, kept or ignored; nothing is written until
**Import** is pressed. A refused import lists the conflicting paths. A process
open in the editor during an import keeps its old revision: saving it after
the import is refused with the usual conflict, so reload it first.
