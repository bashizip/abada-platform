package com.abada.engine.entity;

import com.abada.engine.bpmn.compatibility.BpmnValidationIssue;
import com.abada.engine.bpmn.compatibility.ValidationSeverity;
import com.abada.engine.core.model.EntityBindingMeta;
import com.abada.engine.core.model.ParsedProcessDefinition;
import com.abada.engine.parser.AplParser;
import com.abada.engine.persistence.PersistenceService;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import java.io.IOException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * Deployment side of Business Entities (ADR-004, task B2). When a process
 * declares {@code metadata.entity}, its deployment checks the mapping against
 * the project's Entity Type and pins an immutable copy of that type
 * ({@code entity_types}, a new version only when the document changed), so
 * editing the type never changes what a deployed process seals.
 *
 * <p>Checks: the type exists in the project; every mapped name is a declared
 * top-level field; every required field is mapped; a mapping that reads one
 * declared variable ({@code ${name}}) has a compatible declared type. A change
 * process the type lists but the project has not deployed is a warning: those
 * processes run in {@code change} mode, which arrives with B4.
 */
@Service
public class EntityBindingService {
    /** Deployment-time problems with a process's entity binding. */
    public static final String BINDING_CODE = "ABADA-APL-ENTITY-002";
    /** A change process listed by the type is not deployed in the project. */
    public static final String CHANGE_PROCESS_CODE = "ABADA-APL-ENTITY-003";

    private static final ObjectMapper YAML = new ObjectMapper(new YAMLFactory());
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Pattern SINGLE_VARIABLE = Pattern.compile("\\$\\{\\s*([A-Za-z_][A-Za-z0-9_]*)\\s*}");

    /** What a deployment pins: the binding and the type version it seals against. */
    public record Binding(String typeKey, int typeVersion, String mode, String sealOn, Map<String, String> mapping) {}

    public record Resolution(Binding binding, List<BpmnValidationIssue> errors, List<BpmnValidationIssue> warnings) {
        public boolean ok() {
            return errors.isEmpty();
        }
    }

    /** One pinned Entity Type version. */
    public record PinnedType(String projectId, String typeKey, int version, EntityTypeDocument document,
            String schemaSha256) {}

    private final EntityTypeService types;
    private final PersistenceService persistence;
    private final JdbcTemplate jdbc;

    public EntityBindingService(EntityTypeService types, PersistenceService persistence, JdbcTemplate jdbc) {
        this.types = types;
        this.persistence = persistence;
        this.jdbc = jdbc;
    }

    /** Checks the binding and pins the type version; nothing happens for a process without one. */
    public Resolution resolve(String projectId, ParsedProcessDefinition definition, byte[] source, String deployedBy) {
        EntityBindingMeta meta = definition.getEntityBinding();
        if (meta == null) return new Resolution(null, List.of(), List.of());
        List<BpmnValidationIssue> errors = new ArrayList<>();
        List<BpmnValidationIssue> warnings = new ArrayList<>();
        EntityTypeService.Loaded loaded = types.types(projectId).get(meta.typeKey());
        if (loaded == null) {
            errors.add(issue(BINDING_CODE, ValidationSeverity.ERROR, "/metadata/entity/type", "Entity Type '"
                    + meta.typeKey() + "' does not exist in this project; add it under resources/ first"));
            return new Resolution(null, errors, warnings);
        }
        EntityTypeDocument type = loaded.document();
        Map<String, String> declared = declaredVariableTypes(source);
        for (Map.Entry<String, String> mapped : meta.mapping().entrySet()) {
            String pointer = "/metadata/entity/mapping/" + mapped.getKey();
            EntityTypeDocument.Field field = type.field(mapped.getKey());
            if (field == null) {
                errors.add(issue(BINDING_CODE, ValidationSeverity.ERROR, pointer, "'" + mapped.getKey()
                        + "' is not a field of Entity Type '" + type.key() + "'"));
                continue;
            }
            Matcher single = SINGLE_VARIABLE.matcher(mapped.getValue().strip());
            if (single.matches()) {
                String variableType = declared.get(single.group(1));
                if (variableType != null && !compatible(field.type(), variableType)) {
                    errors.add(issue(BINDING_CODE, ValidationSeverity.ERROR, pointer, "field '" + field.name()
                            + "' is a " + field.type().wireName() + " but variable '" + single.group(1)
                            + "' is declared as " + variableType));
                }
            }
        }
        for (EntityTypeDocument.Field field : type.fields()) {
            if (field.required() && !meta.mapping().containsKey(field.name())) {
                errors.add(issue(BINDING_CODE, ValidationSeverity.ERROR, "/metadata/entity/mapping",
                        "required field '" + field.name() + "' of Entity Type '" + type.key() + "' is not mapped"));
            }
        }
        if (type.businessKey().fromStartInput() != null && !declared.isEmpty()
                && !declared.containsKey(type.businessKey().fromStartInput())) {
            errors.add(issue(BINDING_CODE, ValidationSeverity.ERROR, "/metadata/entity/type", "Entity Type '"
                    + type.key() + "' takes its business key from start input '"
                    + type.businessKey().fromStartInput() + "', which this process does not declare"));
        }
        for (EntityTypeDocument.ChangeProcess change : type.change().processes()) {
            if (persistence.findProcessDefinitionByProjectAndId(projectId, change.key()) == null) {
                warnings.add(issue(CHANGE_PROCESS_CODE, ValidationSeverity.WARNING, "/metadata/entity/type",
                        "change process '" + change.key() + "' listed by Entity Type '" + type.key()
                                + "' is not deployed in this project"));
            }
        }
        if (!errors.isEmpty()) return new Resolution(null, errors, warnings);
        PinnedType pinned = pin(projectId, loaded.resource().getContent(), type, deployedBy);
        if (type.businessKey().parts().stream().anyMatch(part -> part instanceof EntityTypeDocument.Sequence)) {
            // Seals only update this row (which locks it), so concurrent seals never share a number.
            Integer present = jdbc.queryForObject("SELECT COUNT(*) FROM entity_key_sequences WHERE project_id = ?"
                    + " AND type_key = ?", Integer.class, projectId, type.key());
            if (present == null || present == 0) {
                jdbc.update("INSERT INTO entity_key_sequences (project_id, type_key, last_value) VALUES (?, ?, 0)",
                        projectId, type.key());
            }
        }
        return new Resolution(new Binding(type.key(), pinned.version(), meta.mode().wireName(),
                meta.sealOn().wireName(), meta.mapping()), List.of(), warnings);
    }

    /**
     * The latest pinned version of the type when its document is unchanged,
     * otherwise a new immutable version. Callers hold the deployment's
     * transaction; two concurrent deployments of a changed type collide on the
     * primary key and one of them fails, as two deployments of one process do.
     */
    PinnedType pin(String projectId, byte[] content, EntityTypeDocument document, String deployedBy) {
        JsonNode tree;
        try {
            tree = YAML.readTree(content);
        } catch (IOException exception) {
            throw new IllegalStateException("Entity Type '" + document.key() + "' no longer parses", exception);
        }
        String schemaJson = CanonicalJson.write(tree);
        String sha = CanonicalJson.sha256(tree);
        List<Map<String, Object>> latest = jdbc.queryForList("SELECT version, schema_sha256 FROM entity_types"
                + " WHERE project_id = ? AND type_key = ? ORDER BY version DESC", projectId, document.key());
        if (!latest.isEmpty() && sha.equals(latest.getFirst().get("schema_sha256"))) {
            return new PinnedType(projectId, document.key(), ((Number) latest.getFirst().get("version")).intValue(),
                    document, sha);
        }
        int version = latest.isEmpty() ? 1 : ((Number) latest.getFirst().get("version")).intValue() + 1;
        jdbc.update("INSERT INTO entity_types (project_id, type_key, version, schema_json, schema_sha256,"
                + " deployed_by, deployed_at) VALUES (?, ?, ?, ?, ?, ?, ?)", projectId, document.key(), version,
                schemaJson, sha, deployedBy, Timestamp.from(Instant.now()));
        return new PinnedType(projectId, document.key(), version, document, sha);
    }

    /** A pinned type version, or null. */
    public PinnedType pinned(String projectId, String typeKey, int version) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT schema_json, schema_sha256 FROM entity_types"
                + " WHERE project_id = ? AND type_key = ? AND version = ?", projectId, typeKey, version);
        if (rows.isEmpty()) return null;
        try {
            JsonNode tree = JSON.readTree((String) rows.getFirst().get("schema_json"));
            return new PinnedType(projectId, typeKey, version, EntityTypeDocument.parse(tree),
                    (String) rows.getFirst().get("schema_sha256"));
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("Pinned Entity Type " + typeKey + " v" + version + " is unreadable",
                    exception);
        }
    }

    public String toJson(Binding binding) {
        if (binding == null) return null;
        try {
            return JSON.writeValueAsString(binding);
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("Cannot serialise entity binding", exception);
        }
    }

    public Binding fromJson(String json) {
        if (json == null || json.isBlank()) return null;
        try {
            return JSON.readValue(json, Binding.class);
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("Stored entity binding is unreadable", exception);
        }
    }

    static boolean compatible(EntityTypeDocument.FieldType field, String variableType) {
        if ("any".equals(variableType)) return true;
        return switch (field) {
            case STRING, ENUM, DATE, DATETIME -> "string".equals(variableType);
            case NUMBER -> "number".equals(variableType) || "integer".equals(variableType);
            case INTEGER -> "integer".equals(variableType);
            case BOOLEAN -> "boolean".equals(variableType);
            case OBJECT, FILE -> "object".equals(variableType);
            case LIST -> "list".equals(variableType);
        };
    }

    private static Map<String, String> declaredVariableTypes(byte[] source) {
        Map<String, String> declared = new LinkedHashMap<>();
        try {
            JsonNode variables = YAML.readTree(source).path("metadata").path("variables");
            for (JsonNode variable : variables) {
                String name = variable.path("name").asText(null);
                if (name != null) declared.put(name, variable.path("type").asText("any"));
            }
        } catch (IOException ignored) {
            // The parser has already accepted the source.
        }
        return declared;
    }

    private static BpmnValidationIssue issue(String code, ValidationSeverity severity, String path, String message) {
        return new BpmnValidationIssue(code, severity, message, null, null, AplParser.LANGUAGE_VERSION, null, null,
                path);
    }
}
