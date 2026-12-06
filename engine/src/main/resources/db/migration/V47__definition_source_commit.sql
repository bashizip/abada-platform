-- G2: the Git source a definition version was deployed from (repository, ref, commit SHA).
-- Portable SQL (H2 and PostgreSQL). Additive and nullable: every existing version, and every
-- version deployed without source fields, keeps NULLs and behaves as before.
ALTER TABLE process_definitions ADD COLUMN source_repository VARCHAR(500);
ALTER TABLE process_definitions ADD COLUMN source_ref VARCHAR(255);
ALTER TABLE process_definitions ADD COLUMN source_commit VARCHAR(64);
