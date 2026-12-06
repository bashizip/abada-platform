package com.abada.engine.entity;

import com.abada.engine.core.ActivityHistoryService;
import com.abada.engine.core.OutboxService;
import com.abada.engine.core.ProcessInstance;
import com.abada.engine.core.exception.ProcessEngineException;
import com.abada.engine.core.model.EntityBindingMeta;
import com.abada.engine.expression.WorkflowExpressions;
import com.abada.engine.persistence.PersistenceService;
import com.abada.engine.persistence.entity.ProcessDefinitionEntity;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * Seals version 1 of a Business Entity when an instance of a process in
 * {@code create} mode completes (ADR-004 decision 4, task B2), in the
 * transaction of the engine command that completed it: either the instance
 * completes and the entity exists, signed, or neither happens. A failed or
 * cancelled instance creates nothing. Sealing is idempotent per instance.
 *
 * <p>A mapping value that breaks the pinned Entity Type, or a business key
 * that already exists, fails the command loudly instead of sealing a wrong
 * record; the instance stays where it was and the caller sees why.
 */
@Service
public class EntitySealService {
    public static final String CREATED_EVENT = "entity.created";

    private static final ObjectMapper JSON = new ObjectMapper();

    private final EntityBindingService bindings;
    private final EntitySigningKeys keys;
    private final PiiCipher pii;
    private final PersistenceService persistence;
    private final OutboxService outbox;
    private final ActivityHistoryService history;
    private final JdbcTemplate jdbc;

    public EntitySealService(EntityBindingService bindings, EntitySigningKeys keys, PiiCipher pii,
            PersistenceService persistence, OutboxService outbox, ActivityHistoryService history, JdbcTemplate jdbc) {
        this.bindings = bindings;
        this.keys = keys;
        this.pii = pii;
        this.persistence = persistence;
        this.outbox = outbox;
        this.history = history;
        this.jdbc = jdbc;
    }

    /** What a seal produced. */
    public record Sealed(String entityId, String businessKey, int version, String chainSha256) {}

    /** True when the instance must seal now: completed, in create mode, not sealed yet. */
    public boolean due(ProcessInstance instance) {
        EntityBindingMeta meta = instance.getDefinition().getEntityBinding();
        return meta != null && meta.mode() == EntityBindingMeta.Mode.CREATE && instance.isCompleted()
                && !instance.isEndedByParent() && !sealed(instance.getId());
    }

    public Sealed seal(ProcessInstance instance) {
        ProcessDefinitionEntity deployment =
                persistence.findProcessDefinitionByDeploymentId(instance.getProcessDefinitionDeploymentId());
        EntityBindingService.Binding binding = deployment == null ? null
                : bindings.fromJson(deployment.getEntityBinding());
        if (binding == null) {
            throw new ProcessEngineException("Process '" + instance.getDefinition().getId()
                    + "' declares metadata.entity but this version pinned no Entity Type; redeploy it");
        }
        String projectId = instance.getProjectId();
        EntityBindingService.PinnedType type = bindings.pinned(projectId, binding.typeKey(), binding.typeVersion());
        if (type == null) {
            throw new ProcessEngineException("Entity Type '" + binding.typeKey() + "' version "
                    + binding.typeVersion() + " pinned by this process no longer exists");
        }
        JsonNode typeTree = typeTree(projectId, binding);

        Map<String, Object> values = new LinkedHashMap<>();
        for (Map.Entry<String, String> mapped : binding.mapping().entrySet()) {
            try {
                values.put(mapped.getKey(), WorkflowExpressions.compile(mapped.getValue())
                        .evaluate(instance.getVariables()));
            } catch (RuntimeException exception) {
                throw new ProcessEngineException("Entity field '" + mapped.getKey() + "' could not be evaluated: "
                        + exception.getMessage());
            }
        }
        ObjectNode data;
        try {
            data = EntityDataValidator.data(typeTree.path("fields"), values);
        } catch (EntityDataValidator.Invalid invalid) {
            throw new ProcessEngineException("The entity of type '" + binding.typeKey()
                    + "' cannot be sealed: " + invalid.getMessage());
        }

        String businessKey = businessKey(projectId, type.document(), data, instance);
        Integer clash = jdbc.queryForObject("SELECT COUNT(*) FROM entities WHERE project_id = ? AND type_key = ?"
                + " AND business_key = ?", Integer.class, projectId, binding.typeKey(), businessKey);
        if (clash != null && clash > 0) {
            throw new ProcessEngineException("An entity of type '" + binding.typeKey() + "' with business key '"
                    + businessKey + "' already exists");
        }

        String entityId = UUID.randomUUID().toString();
        Instant now = Instant.now();
        Protected protectedData = protect(entityId, type.document(), data);
        ObjectNode stored = protectedData.data();

        ObjectNode content = JSON.createObjectNode();
        content.put("format", EntityChain.CONTENT_FORMAT);
        ObjectNode entity = content.putObject("entity");
        entity.put("id", entityId);
        entity.put("type", binding.typeKey());
        entity.put("type_version", binding.typeVersion());
        entity.put("type_sha256", type.schemaSha256());
        entity.put("business_key", businessKey);
        entity.put("version", 1);
        content.set("data", stored);
        content.set("system", system(instance, deployment, now));
        ObjectNode provenance = content.putObject("provenance");
        for (Iterator<String> names = stored.fieldNames(); names.hasNext();) {
            String name = names.next();
            ObjectNode field = provenance.putObject(name);
            field.put("source", "mapping");
            field.put("expression", binding.mapping().get(name));
            field.put("instance_id", instance.getId());
        }

        String canonical = CanonicalJson.write(content);
        String contentSha = CanonicalJson.sha256(canonical.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        String chainSha = EntityChain.chainSha256(entityId, 1, contentSha, null);
        EntitySigningKeys.Signed signature = keys.sign(EntityChain.signedBytes(chainSha));
        String actor = instance.getStartedBy() == null ? "system" : instance.getStartedBy();
        Timestamp at = Timestamp.from(now);

        jdbc.update("INSERT INTO entities (id, project_id, type_key, business_key, status, head_version,"
                + " created_by_instance_id, created_at, updated_at, row_version) VALUES (?, ?, ?, ?, 'ACTIVE', 1,"
                + " ?, ?, ?, 0)", entityId, projectId, binding.typeKey(), businessKey, instance.getId(), at, at);
        if (protectedData.wrappedKey() != null) {
            jdbc.update("INSERT INTO entity_data_keys (entity_id, project_id, dek_enc, created_at) VALUES (?, ?, ?, ?)",
                    entityId, projectId, protectedData.wrappedKey(), at);
        }
        jdbc.update("INSERT INTO entity_versions (entity_id, version, project_id, type_key, type_version,"
                + " content_json, content_format, content_sha256, prev_chain_sha256, chain_sha256, signature, key_id,"
                + " source_instance_id, committed_by, committed_at, valid_from)"
                + " VALUES (?, 1, ?, ?, ?, ?, ?, ?, NULL, ?, ?, ?, ?, ?, ?, ?)", entityId, projectId,
                binding.typeKey(), binding.typeVersion(), canonical, EntityChain.CONTENT_FORMAT, contentSha, chainSha,
                signature.signature(), signature.keyId(), instance.getId(), actor, at, at);
        jdbc.update("INSERT INTO entity_links (project_id, entity_id, version, instance_id, activity_id, role,"
                + " attached_at) VALUES (?, ?, 1, ?, NULL, 'CREATED_BY', ?)", projectId, entityId, instance.getId(), at);

        // Downstream systems learn of the entity from the outbox, never its field values.
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("entityId", entityId);
        event.put("typeKey", binding.typeKey());
        event.put("typeVersion", binding.typeVersion());
        event.put("businessKey", businessKey);
        event.put("version", 1);
        event.put("chainSha256", chainSha);
        event.put("keyId", signature.keyId());
        event.put("processInstanceId", instance.getId());
        event.put("processKey", instance.getDefinition().getId());
        outbox.enqueue(CREATED_EVENT, "entity", entityId, projectId, event);
        history.record("ENTITY_SEALED", instance, null, Map.of("entityId", entityId, "typeKey", binding.typeKey(),
                "businessKey", businessKey, "version", 1, "chainSha256", chainSha));
        return new Sealed(entityId, businessKey, 1, chainSha);
    }

    private boolean sealed(String instanceId) {
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM entities WHERE created_by_instance_id = ?",
                Integer.class, instanceId);
        return count != null && count > 0;
    }

    private JsonNode typeTree(String projectId, EntityBindingService.Binding binding) {
        String json = jdbc.queryForObject("SELECT schema_json FROM entity_types WHERE project_id = ? AND type_key = ?"
                + " AND version = ?", String.class, projectId, binding.typeKey(), binding.typeVersion());
        try {
            return JSON.readTree(json);
        } catch (java.io.IOException exception) {
            throw new IllegalStateException("Pinned Entity Type is unreadable", exception);
        }
    }

    private String businessKey(String projectId, EntityTypeDocument type, ObjectNode data, ProcessInstance instance) {
        EntityTypeDocument.BusinessKey key = type.businessKey();
        String value;
        if (key.fromStartInput() != null) {
            Object input = instance.getVariable(key.fromStartInput());
            if (input == null || input.toString().isBlank()) {
                throw new ProcessEngineException("The business key comes from start input '" + key.fromStartInput()
                        + "', which this instance does not have");
            }
            value = input instanceof Number number ? CanonicalJson.es6(number.doubleValue()) : input.toString();
        } else {
            StringBuilder built = new StringBuilder();
            for (EntityTypeDocument.KeyPart part : key.parts()) {
                switch (part) {
                    case EntityTypeDocument.Literal literal -> built.append(literal.text());
                    case EntityTypeDocument.FieldRef ref -> {
                        JsonNode field = data.path(ref.field());
                        built.append(field.isNumber() ? CanonicalJson.es6(field.doubleValue()) : field.asText());
                    }
                    case EntityTypeDocument.Sequence sequence -> {
                        long next = nextSequence(projectId, type.key());
                        String digits = Long.toString(next);
                        if (digits.length() > sequence.digits()) {
                            throw new ProcessEngineException("The ${seq:" + sequence.digits() + "} sequence of '"
                                    + type.key() + "' is exhausted at " + next);
                        }
                        built.append("0".repeat(sequence.digits() - digits.length())).append(digits);
                    }
                }
            }
            value = built.toString();
        }
        if (value.length() > 255 || value.chars().anyMatch(Character::isISOControl)) {
            throw new ProcessEngineException("Business key '" + value + "' is longer than 255 characters or holds"
                    + " control characters");
        }
        return value;
    }

    /**
     * The next value of the type's {@code ${seq:N}} counter. The row is created
     * when the type is pinned, so this only updates it, which locks it until
     * the command commits: two seals never get the same number, and a rolled
     * back seal gives its number back.
     */
    private long nextSequence(String projectId, String typeKey) {
        int updated = jdbc.update("UPDATE entity_key_sequences SET last_value = last_value + 1"
                + " WHERE project_id = ? AND type_key = ?", projectId, typeKey);
        if (updated == 0) {
            throw new ProcessEngineException("The business-key sequence of '" + typeKey + "' is missing; redeploy"
                    + " the process");
        }
        return jdbc.queryForObject("SELECT last_value FROM entity_key_sequences WHERE project_id = ? AND type_key = ?",
                Long.class, projectId, typeKey);
    }

    /** Data as stored and the entity's wrapped data key (null when the type has no pii field). */
    private record Protected(ObjectNode data, String wrappedKey) {}

    /** Data as stored: {@code pii} fields replaced by {@code {"$pii": ciphertext}}. */
    private Protected protect(String entityId, EntityTypeDocument type, ObjectNode data) {
        if (!hasPii(type)) return new Protected(data, null);
        PiiCipher.DataKey key = pii.newDataKey();
        ObjectNode stored = JSON.createObjectNode();
        for (Iterator<Map.Entry<String, JsonNode>> it = data.fields(); it.hasNext();) {
            Map.Entry<String, JsonNode> field = it.next();
            EntityTypeDocument.Field declared = type.field(field.getKey());
            if (declared != null && containsPii(declared)) {
                stored.putObject(field.getKey()).put(EntityReader.PII_MARKER,
                        pii.encrypt(key.key(), entityId, field.getKey(), CanonicalJson.write(field.getValue())));
            } else {
                stored.set(field.getKey(), field.getValue());
            }
        }
        return new Protected(stored, key.wrapped());
    }

    static boolean hasPii(EntityTypeDocument type) {
        return type.fields().stream().anyMatch(EntitySealService::containsPii);
    }

    /** A field is encrypted as a whole when it, or anything inside it, is {@code pii}. */
    static boolean containsPii(EntityTypeDocument.Field field) {
        if (field.classification() == EntityTypeDocument.Classification.PII) return true;
        if (field.fields().stream().anyMatch(EntitySealService::containsPii)) return true;
        return field.items() != null && containsPii(field.items());
    }

    private static ObjectNode system(ProcessInstance instance, ProcessDefinitionEntity deployment, Instant now) {
        ObjectNode system = JSON.createObjectNode();
        system.put("instance_id", instance.getId());
        system.put("root_instance_id", instance.getRootInstanceId());
        system.put("process_key", instance.getDefinition().getId());
        system.put("process_version", deployment.getVersion());
        system.put("deployment_id", deployment.getDeploymentId());
        system.put("started_by", instance.getStartedBy());
        system.put("started_at", instance.getStartDate() == null ? null : instance.getStartDate().toString());
        system.put("ended_at", (instance.getEndDate() == null ? now : instance.getEndDate()).toString());
        system.put("sealed_at", now.toString());
        return system;
    }
}
