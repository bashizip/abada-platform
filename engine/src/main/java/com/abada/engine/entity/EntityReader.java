package com.abada.engine.entity;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Reads and verifies Business Entities (ADR-004, task B2). There is no write
 * path here: entities are created by sealing and, from B4, changed by change
 * requests only.
 *
 * <p>Verification recomputes every version from what is stored: the RFC 8785
 * hash of its content, the chain link to the previous version and the
 * Ed25519 signature with the key the version names. Any edit of a stored
 * version, a deleted version or a head pointer that disagrees with the chain
 * is reported.
 */
@Service
public class EntityReader {
    /** Key of the object that replaces a {@code pii} value in stored content. */
    public static final String PII_MARKER = "$pii";

    private static final ObjectMapper JSON = new ObjectMapper();

    public record EntitySummary(String id, String projectId, String typeKey, String businessKey, String status,
            int headVersion, String createdByInstanceId, Instant createdAt, Instant updatedAt) {}

    public record EntityVersion(String entityId, int version, String typeKey, int typeVersion, JsonNode content,
            String contentSha256, String prevChainSha256, String chainSha256, String signature, String keyId,
            String sourceInstanceId, String committedBy, Instant committedAt) {}

    public record VersionCheck(int version, boolean contentIntact, boolean chainIntact, boolean signatureValid,
            String keyId) {}

    public record Verification(String entityId, boolean valid, int headVersion, List<VersionCheck> versions,
            List<String> problems) {}

    private final JdbcTemplate jdbc;
    private final EntitySigningKeys keys;
    private final PiiCipher pii;

    public EntityReader(JdbcTemplate jdbc, EntitySigningKeys keys, PiiCipher pii) {
        this.jdbc = jdbc;
        this.keys = keys;
        this.pii = pii;
    }

    public List<EntitySummary> list(String projectId, String typeKey, String businessKey, int page, int size) {
        StringBuilder sql = new StringBuilder("SELECT id, project_id, type_key, business_key, status, head_version,"
                + " created_by_instance_id, created_at, updated_at FROM entities WHERE project_id = ?");
        List<Object> args = new ArrayList<>(List.of(projectId));
        if (typeKey != null && !typeKey.isBlank()) {
            sql.append(" AND type_key = ?");
            args.add(typeKey);
        }
        if (businessKey != null && !businessKey.isBlank()) {
            sql.append(" AND business_key = ?");
            args.add(businessKey);
        }
        sql.append(" ORDER BY created_at DESC, id LIMIT ? OFFSET ?");
        args.add(size);
        args.add((long) page * size);
        return jdbc.query(sql.toString(), (row, index) -> summary(row), args.toArray());
    }

    public Optional<EntitySummary> find(String projectId, String entityId) {
        return jdbc.query("SELECT id, project_id, type_key, business_key, status, head_version,"
                + " created_by_instance_id, created_at, updated_at FROM entities WHERE project_id = ? AND id = ?",
                (row, index) -> summary(row), projectId, entityId).stream().findFirst();
    }

    /**
     * One version as stored, with its {@code pii} values decrypted when
     * {@code revealPii} is true and left as {@code {"$pii": "…"}} otherwise.
     */
    public Optional<EntityVersion> version(String projectId, String entityId, int version, boolean revealPii) {
        return jdbc.query("SELECT entity_id, version, type_key, type_version, content_json, content_sha256,"
                + " prev_chain_sha256, chain_sha256, signature, key_id, source_instance_id, committed_by, committed_at"
                + " FROM entity_versions WHERE project_id = ? AND entity_id = ? AND version = ?", (row, index) -> {
                    JsonNode content = read(row.getString(5));
                    if (revealPii) content = reveal(entityId, content);
                    return new EntityVersion(row.getString(1), row.getInt(2), row.getString(3), row.getInt(4), content,
                            row.getString(6), row.getString(7), row.getString(8), row.getString(9), row.getString(10),
                            row.getString(11), row.getString(12), row.getTimestamp(13).toInstant());
                }, projectId, entityId, version).stream().findFirst();
    }

    @Transactional(readOnly = true)
    public Optional<Verification> verify(String projectId, String entityId) {
        Optional<EntitySummary> entity = find(projectId, entityId);
        if (entity.isEmpty()) return Optional.empty();
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT version, content_json, content_sha256,"
                + " prev_chain_sha256, chain_sha256, signature, key_id FROM entity_versions"
                + " WHERE entity_id = ? ORDER BY version", entityId);
        List<VersionCheck> checks = new ArrayList<>();
        List<String> problems = new ArrayList<>();
        String previous = null;
        int expected = 1;
        for (Map<String, Object> row : rows) {
            int version = ((Number) row.get("version")).intValue();
            if (version != expected) problems.add("version " + expected + " is missing");
            expected = version + 1;
            String storedContentSha = (String) row.get("content_sha256");
            String storedChainSha = (String) row.get("chain_sha256");
            String storedPrevious = (String) row.get("prev_chain_sha256");
            boolean contentIntact;
            JsonNode content = null;
            try {
                content = JSON.readTree((String) row.get("content_json"));
                contentIntact = CanonicalJson.sha256(content).equals(storedContentSha);
            } catch (IOException | RuntimeException exception) {
                contentIntact = false;
            }
            if (!contentIntact) problems.add("version " + version + ": content does not match its hash");
            if (content != null && contentIntact) {
                JsonNode header = content.path("entity");
                if (!entityId.equals(header.path("id").asText()) || header.path("version").asInt() != version
                        || !entity.get().businessKey().equals(header.path("business_key").asText())
                        || !entity.get().typeKey().equals(header.path("type").asText())) {
                    contentIntact = false;
                    problems.add("version " + version + ": content names another entity, version, key or type");
                }
            }
            String recomputed = EntityChain.chainSha256(entityId, version, storedContentSha, previous);
            boolean chainIntact = recomputed.equals(storedChainSha) && java.util.Objects.equals(previous, storedPrevious);
            if (!chainIntact) problems.add("version " + version + ": chain link is broken");
            String keyId = (String) row.get("key_id");
            boolean signatureValid;
            try {
                signatureValid = keys.verify(keyId, EntityChain.signedBytes(storedChainSha),
                        (String) row.get("signature"));
            } catch (IllegalArgumentException malformed) {
                signatureValid = false;
            }
            if (!signatureValid) problems.add("version " + version + ": signature does not verify with key " + keyId);
            checks.add(new VersionCheck(version, contentIntact, chainIntact, signatureValid, keyId));
            previous = storedChainSha;
        }
        int head = entity.get().headVersion();
        if (rows.isEmpty()) {
            problems.add("the entity has no versions");
        } else if (((Number) rows.getLast().get("version")).intValue() != head) {
            problems.add("head version " + head + " is not the last version of the chain");
        }
        return Optional.of(new Verification(entityId, problems.isEmpty(), head, checks, problems));
    }

    private JsonNode reveal(String entityId, JsonNode content) {
        JsonNode data = content.path("data");
        if (!data.isObject()) return content;
        byte[] key = null;
        ObjectNode copy = content.deepCopy();
        ObjectNode revealed = (ObjectNode) copy.path("data");
        for (Iterator<Map.Entry<String, JsonNode>> it = data.fields(); it.hasNext();) {
            Map.Entry<String, JsonNode> field = it.next();
            JsonNode value = field.getValue();
            if (!value.isObject() || value.size() != 1 || !value.has(PII_MARKER)) continue;
            if (key == null) {
                List<String> wrapped = jdbc.queryForList("SELECT dek_enc FROM entity_data_keys WHERE entity_id = ?"
                        + " AND destroyed_at IS NULL", String.class, entityId);
                if (wrapped.isEmpty() || wrapped.getFirst() == null) return copy;
                key = pii.unwrap(wrapped.getFirst());
            }
            String plaintext = pii.decrypt(key, entityId, field.getKey(), value.path(PII_MARKER).asText());
            revealed.set(field.getKey(), read(plaintext));
        }
        return copy;
    }

    private static JsonNode read(String json) {
        try {
            return JSON.readTree(json.getBytes(StandardCharsets.UTF_8));
        } catch (IOException exception) {
            throw new IllegalStateException("Stored entity content is not JSON", exception);
        }
    }

    private static EntitySummary summary(java.sql.ResultSet row) throws java.sql.SQLException {
        return new EntitySummary(row.getString(1), row.getString(2), row.getString(3), row.getString(4),
                row.getString(5), row.getInt(6), row.getString(7), row.getTimestamp(8).toInstant(),
                row.getTimestamp(9).toInstant());
    }
}
