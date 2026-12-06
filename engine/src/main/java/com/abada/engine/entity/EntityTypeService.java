package com.abada.engine.entity;

import com.abada.engine.bpmn.compatibility.BpmnValidationIssue;
import com.abada.engine.bpmn.compatibility.ValidationSeverity;
import com.abada.engine.persistence.entity.ProjectResourceEntity;
import com.abada.engine.persistence.repository.ProjectResourceRepository;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.springframework.stereotype.Service;

/**
 * The project side of Entity Types (ADR-004, task B1): checks an
 * {@code ENTITY_TYPE} resource before it is saved, so only valid documents with
 * a key unique in the project are ever stored, and lists a project's types.
 *
 * <p>An Entity Type resource is a draft that people edit. The immutable,
 * versioned copy a deployment pins (table {@code entity_types}) arrives with
 * B2; nothing here changes how processes deploy or run.
 */
@Service
public class EntityTypeService {
    /** The document breaks the Entity Type JSON Schema. */
    public static final String SCHEMA_CODE = "ABADA-ENTITY-001";
    /** The document breaks a rule the schema cannot express. */
    public static final String RULE_CODE = "ABADA-ENTITY-002";
    /** Another Entity Type of the project already uses the key. */
    public static final String DUPLICATE_CODE = "ABADA-ENTITY-003";

    /** One loaded type and the resource it came from. */
    public record Loaded(EntityTypeDocument document, ProjectResourceEntity resource) {}

    /** Result of a side-effect-free validation, in the APL contract's issue shape. */
    public record Validation(boolean valid, String typeKey, List<BpmnValidationIssue> issues) {}

    private final ProjectResourceRepository resources;

    public EntityTypeService(ProjectResourceRepository resources) {
        this.resources = resources;
    }

    /**
     * Checks a document before it is saved: valid against the schema and its
     * rules, and no other Entity Type of the project uses the same key.
     *
     * @param resourceId the resource being replaced, or null for a new one
     */
    public EntityTypeDocument validateForSave(String projectId, String resourceId, byte[] content) {
        EntityTypeDocument document = EntityTypeDocument.parse(content);
        String clash = clash(projectId, resourceId, document.key());
        if (clash != null) {
            throw new EntityTypeDocument.InvalidEntityTypeException(List.of(new EntityTypeDocument.Issue(
                    "/metadata/key", "entity type '" + document.key() + "' already exists in this project ("
                            + clash + ")")), false);
        }
        return document;
    }

    /**
     * Validates without saving. With a project, the key must also be free in
     * it; {@code resourceId} names the resource being edited, whose own key
     * does not count as a clash.
     */
    public Validation validate(JsonNode root, String projectId, String resourceId) {
        EntityTypeDocument document;
        try {
            document = EntityTypeDocument.parse(root);
        } catch (EntityTypeDocument.InvalidEntityTypeException exception) {
            String code = exception.schemaViolation() ? SCHEMA_CODE : RULE_CODE;
            return new Validation(false, null, exception.issues().stream()
                    .map(issue -> issue(code, issue)).toList());
        }
        if (projectId != null && !projectId.isBlank()) {
            String clash = clash(projectId, resourceId, document.key());
            if (clash != null) {
                return new Validation(false, document.key(), List.of(issue(DUPLICATE_CODE,
                        new EntityTypeDocument.Issue("/metadata/key", "entity type '" + document.key()
                                + "' already exists in this project (" + clash + ")"))));
            }
        }
        return new Validation(true, document.key(), List.of());
    }

    /** The project's Entity Types by key. Documents that no longer parse are skipped. */
    public Map<String, Loaded> types(String projectId) {
        Map<String, Loaded> types = new LinkedHashMap<>();
        for (ProjectResourceEntity resource : resources.findByProjectIdAndKindOrderByNameAsc(projectId,
                ProjectResourceEntity.Kind.ENTITY_TYPE)) {
            try {
                EntityTypeDocument document = EntityTypeDocument.parse(resource.getContent());
                types.putIfAbsent(document.key(), new Loaded(document, resource));
            } catch (EntityTypeDocument.InvalidEntityTypeException ignored) {
                // Rejected on save; a document saved before a rule tightened simply does not resolve.
            }
        }
        return types;
    }

    /** The name of another ENTITY_TYPE resource that already uses the key, or null. */
    private String clash(String projectId, String resourceId, String key) {
        for (ProjectResourceEntity other : resources.findByProjectIdAndKindOrderByNameAsc(projectId,
                ProjectResourceEntity.Kind.ENTITY_TYPE)) {
            if (Objects.equals(other.getId(), resourceId)) continue;
            try {
                if (key.equals(EntityTypeDocument.parse(other.getContent()).key())) return other.getName();
            } catch (EntityTypeDocument.InvalidEntityTypeException ignored) {
                // An unreadable document holds no key.
            }
        }
        return null;
    }

    private static BpmnValidationIssue issue(String code, EntityTypeDocument.Issue issue) {
        return new BpmnValidationIssue(code, ValidationSeverity.ERROR, issue.message(), null, null,
                EntityTypeDocument.VERSION, null, null, issue.path());
    }

    /** The issues of a rejected save, as {@code ApiException} details. */
    public static List<Map<String, String>> details(EntityTypeDocument.InvalidEntityTypeException exception) {
        List<Map<String, String>> details = new ArrayList<>();
        exception.issues().forEach(issue -> details.add(Map.of("path", issue.path(), "message", issue.message())));
        return details;
    }
}
