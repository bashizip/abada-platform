package com.abada.engine.apl;

import com.abada.engine.bpmn.compatibility.BpmnValidationException;
import com.abada.engine.bpmn.compatibility.BpmnValidationIssue;
import com.abada.engine.bpmn.compatibility.ValidationSeverity;
import com.abada.engine.entity.EntityTypeDocument;
import com.abada.engine.entity.EntityTypeService;
import com.abada.engine.expression.ExecutionPolicy;
import com.abada.engine.parser.AplParser;
import com.abada.engine.parser.AplSchema;
import com.abada.engine.project.ProjectAccessService;
import com.abada.engine.tools.ToolRegistryService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import org.springframework.stereotype.Service;

/**
 * The public APL contract: the JSON Schema this engine accepts and a
 * side-effect-free validation that runs exactly the deployment pipeline
 * (schema, semantic parser, expression and execution policy, variable check).
 * Nothing here persists state or writes history.
 */
@Service
public class AplContractService {
    /** What a validated source declares: an APL process, or an Entity Type (ADR-004). */
    public enum SourceKind { PROCESS, ENTITY_TYPE }

    /** {@code processKey} for a process, {@code entityTypeKey} for an Entity Type. */
    public record Validation(boolean valid, String processKey, List<BpmnValidationIssue> issues,
            SourceKind kind, String entityTypeKey) {
        public Validation(boolean valid, String processKey, List<BpmnValidationIssue> issues) {
            this(valid, processKey, issues, SourceKind.PROCESS, null);
        }
    }
    public record ServedSchema(String json, String etag) {}

    private final AplParser parser;
    private final ObjectMapper objectMapper;
    private final ToolRegistryService toolRegistry;
    private final ProjectAccessService access;
    private final EntityTypeService entityTypes;
    private static final ObjectMapper YAML = new ObjectMapper(new YAMLFactory());

    public AplContractService(AplParser parser, ObjectMapper objectMapper, ToolRegistryService toolRegistry,
            ProjectAccessService access, EntityTypeService entityTypes) {
        this.parser = parser;
        this.entityTypes = entityTypes;
        this.objectMapper = objectMapper;
        this.toolRegistry = toolRegistry;
        this.access = access;
    }

    /**
     * The classpath schema with this deployment's runtime values: the allowed
     * agent models as the {@code agentModel} enum and {@code x-abada-runtime}.
     */
    public ServedSchema schema() {
        ObjectNode document = (ObjectNode) AplSchema.instance().document();
        List<String> models = parser.allowedAgentModels().stream().sorted().toList();
        if (!models.isEmpty()) {
            ArrayNode values = ((ObjectNode) document.at("/$defs/agentModel")).putArray("enum");
            models.forEach(values::add);
        }
        ObjectNode runtime = document.putObject("x-abada-runtime");
        runtime.put("languageVersion", AplParser.LANGUAGE_VERSION);
        runtime.put("scriptsEnabled", ExecutionPolicy.scriptsEnabled());
        runtime.put("schemaViolations", "WARNING");
        runtime.put("maxSourceBytes", AplParser.MAX_DEPLOYMENT_BYTES);
        models.forEach(runtime.putArray("allowedAgentModels")::add);
        try {
            String json = objectMapper.writeValueAsString(document);
            return new ServedSchema(json, "\"" + sha256(json) + "\"");
        } catch (com.fasterxml.jackson.core.JsonProcessingException exception) {
            throw new IllegalStateException("Cannot serialize the APL schema", exception);
        }
    }

    public Validation validate(String source) {
        return validate(source, null);
    }

    /**
     * Validates as deployment would. With a project, tool references are also
     * resolved against its tool servers (deployment always does this).
     */
    public Validation validate(String source, String projectId) {
        return validate(source, projectId, null);
    }

    /**
     * Validates as deployment would. With a project, tool references are also
     * resolved against its tool servers (deployment always does this).
     *
     * <p>A source declaring {@code kind: EntityType} is validated as an Entity
     * Type instead (ADR-004, B1); with a project its key must also be free
     * there, {@code resourceId} naming the resource being edited. APL
     * documents never carry {@code kind}, so the dispatch is unambiguous.
     */
    public Validation validate(String source, String projectId, String resourceId) {
        byte[] bytes = source.getBytes(StandardCharsets.UTF_8);
        if (projectId != null && !projectId.isBlank()) access.requireVisible(projectId);
        JsonNode entityType = entityTypeRoot(bytes);
        if (entityType != null) {
            var result = entityTypes.validate(entityType, projectId, resourceId);
            return new Validation(result.valid(), null, result.issues(), SourceKind.ENTITY_TYPE,
                    result.typeKey());
        }
        try {
            var result = parser.parseDetailed(bytes);
            List<BpmnValidationIssue> issues = new ArrayList<>(result.report().issues());
            if (projectId != null && !projectId.isBlank()) {
                List<BpmnValidationIssue> toolErrors = toolRegistry.resolve(projectId, bytes).errors();
                if (!toolErrors.isEmpty()) {
                    issues.addAll(0, toolErrors);
                    return new Validation(false, null, List.copyOf(issues));
                }
            }
            return new Validation(true, result.definition().getId(), List.copyOf(issues));
        } catch (BpmnValidationException exception) {
            List<BpmnValidationIssue> issues = new ArrayList<>(exception.getIssues());
            boolean valid = issues.stream().noneMatch(issue -> issue.severity() == ValidationSeverity.ERROR);
            return new Validation(valid, null, List.copyOf(issues));
        }
    }

    /** The YAML tree when the source declares an Entity Type, else null (APL, or unreadable). */
    private static JsonNode entityTypeRoot(byte[] bytes) {
        if (bytes.length > EntityTypeDocument.MAX_BYTES) return null;
        try {
            JsonNode root = YAML.readTree(bytes);
            return EntityTypeDocument.declaresEntityType(root) ? root : null;
        } catch (IOException | RuntimeException exception) {
            return null; // the APL parser reports unreadable sources
        }
    }

    private static String sha256(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException(exception);
        }
    }
}
