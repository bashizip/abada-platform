-- B1 (ADR-004): a project resource may now be a Business Entity type (YAML
-- validated against entity-type-v1.schema.json by the engine on every save).
-- Portable SQL (H2 and PostgreSQL). Additive only: existing rows keep their kind.
ALTER TABLE project_resources DROP CONSTRAINT ck_project_resource_kind;
ALTER TABLE project_resources ADD CONSTRAINT ck_project_resource_kind
    CHECK (kind IN ('FORM', 'RESOURCE', 'TOOL_SERVER', 'ENTITY_TYPE'));
