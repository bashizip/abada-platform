package com.abada.engine.entity;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import com.networknt.schema.JsonSchema;
import com.networknt.schema.JsonSchemaFactory;
import com.networknt.schema.PathType;
import com.networknt.schema.SchemaValidatorsConfig;
import com.networknt.schema.SpecVersion;
import com.networknt.schema.ValidationMessage;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * An {@code ENTITY_TYPE} project resource (ADR-004, task B1): the declared
 * schema of a family of Business Entities. Parsed from YAML and validated
 * against {@code classpath:apl/entity-type-v1.schema.json} plus the rules a
 * schema cannot express (unique field names, business-key template, change
 * processes naming declared fields).
 *
 * <p>Parsing is pure: no database, no project lookup. Rules that need the
 * project (unique type key) live in {@link EntityTypeService}; rules that need
 * deployed processes (every change process exists, mapping types match) are
 * checked at deployment from B2.
 */
public record EntityTypeDocument(String key, String name, String description, String owner,
        BusinessKey businessKey, List<Field> fields, ChangePolicy change, Retention retention) {

    public static final String SCHEMA_RESOURCE = "apl/entity-type-v1.schema.json";
    public static final String VERSION = "abada.io/v1";
    public static final String KIND = "EntityType";
    /** Entity Type documents are small; anything larger is a mistake. */
    public static final int MAX_BYTES = 256 * 1024;
    /** Longest business key a template may produce with its literals and sequence. */
    public static final int MAX_LITERAL_KEY_LENGTH = 128;

    public enum FieldType {
        STRING, NUMBER, INTEGER, BOOLEAN, DATE, DATETIME, ENUM, OBJECT, LIST, FILE;

        static FieldType fromWire(String value) {
            return valueOf(value.toUpperCase(java.util.Locale.ROOT));
        }

        public String wireName() {
            return name().toLowerCase(java.util.Locale.ROOT);
        }

        /** Types whose value can appear in a business key. */
        boolean keyable() {
            return this == STRING || this == NUMBER || this == INTEGER || this == ENUM || this == DATE;
        }
    }

    public enum Classification {
        PUBLIC, SENSITIVE, PII;

        public String wireName() {
            return name().toLowerCase(java.util.Locale.ROOT);
        }
    }

    /** One declared field. {@code fields} for objects, {@code items} for lists. */
    public record Field(String name, FieldType type, String label, String description, boolean required,
            Classification classification, List<String> enumValues, List<Field> fields, Field items) {
        public Field {
            enumValues = enumValues == null ? List.of() : List.copyOf(enumValues);
            fields = fields == null ? List.of() : List.copyOf(fields);
        }
    }

    /** A business-key template part: literal text, a field, or the sequence. */
    public sealed interface KeyPart permits Literal, FieldRef, Sequence {}
    public record Literal(String text) implements KeyPart {}
    public record FieldRef(String field) implements KeyPart {}
    public record Sequence(int digits) implements KeyPart {}

    /** Exactly one of {@code template} (with its parts) or {@code fromStartInput}. */
    public record BusinessKey(String template, List<KeyPart> parts, String fromStartInput) {
        public BusinessKey {
            parts = parts == null ? List.of() : List.copyOf(parts);
        }
    }

    public record Approvals(int min, boolean fourEyes) {}

    public record ChangeProcess(String key, String description, List<String> fields, Approvals approvals) {
        public ChangeProcess {
            fields = List.copyOf(fields);
        }
    }

    /** Defaults apply when the document omits them: one approver, four-eyes, two for sensitive changes. */
    public record ChangePolicy(Approvals defaults, int sensitiveFieldsNeed, List<ChangeProcess> processes) {
        public static final Approvals DEFAULT_APPROVALS = new Approvals(1, true);
        public static final int DEFAULT_SENSITIVE_FIELDS_NEED = 2;

        public ChangePolicy {
            processes = List.copyOf(processes);
        }
    }

    public record Retention(Integer years, boolean legalHoldAllowed) {}

    /** One problem with its JSON Pointer inside the document. */
    public record Issue(String path, String message) {}

    public static final class InvalidEntityTypeException extends RuntimeException {
        private final List<Issue> issues;
        private final boolean schema;

        public InvalidEntityTypeException(List<Issue> issues, boolean schema) {
            super(issues.isEmpty() ? "Invalid entity type document"
                    : "Invalid entity type document: " + issues.get(0).path() + " " + issues.get(0).message());
            this.issues = List.copyOf(issues);
            this.schema = schema;
        }

        public List<Issue> issues() {
            return issues;
        }

        /** True when the document breaks the JSON Schema; false for semantic rules. */
        public boolean schemaViolation() {
            return schema;
        }
    }

    private static final ObjectMapper YAML = new ObjectMapper(new YAMLFactory());
    private static final JsonSchema SCHEMA = loadSchema();
    private static final Pattern PLACEHOLDER = Pattern.compile("\\$\\{([^}]*)}");
    private static final Pattern SEQUENCE = Pattern.compile("seq:(\\d{1,2})");
    private static final Pattern FIELD_REF = Pattern.compile("[a-z][a-z0-9_]{0,63}");
    private static final Pattern LITERAL = Pattern.compile("[A-Za-z0-9._/-]*");

    public EntityTypeDocument {
        fields = List.copyOf(fields);
    }

    /** True when a YAML tree declares itself an Entity Type ({@code kind: EntityType}). */
    public static boolean declaresEntityType(JsonNode root) {
        return root != null && root.isObject() && KIND.equals(root.path("kind").asText(null));
    }

    /** The declared field by top-level name, or null. */
    public Field field(String fieldName) {
        for (Field field : fields) {
            if (field.name().equals(fieldName)) return field;
        }
        return null;
    }

    public static EntityTypeDocument parse(byte[] content) {
        if (content == null || content.length == 0) {
            throw new InvalidEntityTypeException(List.of(new Issue("/", "entity type document is empty")), true);
        }
        if (content.length > MAX_BYTES) {
            throw new InvalidEntityTypeException(List.of(new Issue("/",
                    "entity type document exceeds " + MAX_BYTES / 1024 + " KiB")), true);
        }
        JsonNode root;
        try {
            root = YAML.readTree(content);
        } catch (IOException exception) {
            throw new InvalidEntityTypeException(List.of(new Issue("/", "not valid YAML: "
                    + (exception instanceof com.fasterxml.jackson.core.JsonProcessingException parse
                            ? parse.getOriginalMessage() : exception.getMessage()))), true);
        }
        return parse(root);
    }

    public static EntityTypeDocument parse(JsonNode root) {
        if (root == null || !root.isObject()) {
            throw new InvalidEntityTypeException(List.of(new Issue("/", "must be a YAML mapping")), true);
        }
        List<Issue> issues = new ArrayList<>();
        for (ValidationMessage message : SCHEMA.validate(root)) {
            String path = message.getInstanceLocation().toString();
            issues.add(new Issue(path.isEmpty() ? "/" : path, message.getMessage()));
        }
        if (!issues.isEmpty()) {
            issues.sort(Comparator.comparing(Issue::path));
            throw new InvalidEntityTypeException(dedupe(issues), true);
        }

        List<Field> fields = fields(root.path("fields"), "/fields", issues);
        Map<String, Field> byName = new LinkedHashMap<>();
        fields.forEach(field -> byName.putIfAbsent(field.name(), field));
        BusinessKey businessKey = businessKey(root.path("business_key"), byName, issues);
        ChangePolicy change = change(root.path("change"), byName, issues);
        JsonNode retention = root.path("retention");
        Retention retained = retention.isMissingNode() ? null : new Retention(
                retention.hasNonNull("years") ? retention.path("years").asInt() : null,
                !"not_allowed".equals(retention.path("legal_hold").asText("allowed")));
        if (!issues.isEmpty()) throw new InvalidEntityTypeException(issues, false);

        JsonNode metadata = root.path("metadata");
        return new EntityTypeDocument(metadata.path("key").asText(), metadata.path("name").asText(),
                metadata.path("description").asText(null), metadata.path("owner").asText(null),
                businessKey, fields, change, retained);
    }

    private static List<Field> fields(JsonNode array, String pointer, List<Issue> issues) {
        List<Field> fields = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (int index = 0; index < array.size(); index++) {
            JsonNode node = array.get(index);
            String at = pointer + "/" + index;
            String name = node.path("name").asText();
            if (!seen.add(name)) issues.add(new Issue(at + "/name", "field '" + name + "' is declared twice"));
            fields.add(field(node, at, name, issues));
        }
        return fields;
    }

    private static Field field(JsonNode node, String at, String name, List<Issue> issues) {
        FieldType type = FieldType.fromWire(node.path("type").asText());
        checkConstraints(node, at, type, issues);
        List<String> enumValues = enumValues(node, at, type, issues);
        List<Field> children = List.of();
        Field items = null;
        if (node.has("fields")) {
            if (type != FieldType.OBJECT) {
                issues.add(new Issue(at + "/fields", "only object fields declare fields"));
            } else {
                children = fields(node.path("fields"), at + "/fields", issues);
            }
        }
        if (node.has("items")) {
            if (type != FieldType.LIST) {
                issues.add(new Issue(at + "/items", "only list fields declare items"));
            } else {
                JsonNode itemNode = node.path("items");
                FieldType itemType = FieldType.fromWire(itemNode.path("type").asText());
                if (itemType == FieldType.LIST) {
                    issues.add(new Issue(at + "/items/type", "a list of lists is not supported; use a list of objects"));
                }
                List<String> itemEnum = enumValues(itemNode, at + "/items", itemType, issues);
                List<Field> itemFields = List.of();
                if (itemNode.has("fields")) {
                    if (itemType != FieldType.OBJECT) {
                        issues.add(new Issue(at + "/items/fields", "only object items declare fields"));
                    } else {
                        itemFields = fields(itemNode.path("fields"), at + "/items/fields", issues);
                    }
                }
                items = new Field("items", itemType, null, null, false, Classification.PUBLIC, itemEnum,
                        itemFields, null);
            }
        } else if (type == FieldType.LIST) {
            issues.add(new Issue(at, "list field '" + name + "' must declare items"));
        }
        Classification classification = Classification.valueOf(
                node.path("classification").asText("public").toUpperCase(java.util.Locale.ROOT));
        return new Field(name, type, node.path("label").asText(null), node.path("description").asText(null),
                node.path("required").asBoolean(false), classification, enumValues, children, items);
    }

    private static List<String> enumValues(JsonNode node, String at, FieldType type, List<Issue> issues) {
        if (!node.has("enum")) {
            if (type == FieldType.ENUM) issues.add(new Issue(at, "an enum field must list its values in enum"));
            return List.of();
        }
        if (type != FieldType.ENUM && type != FieldType.STRING) {
            issues.add(new Issue(at + "/enum", "enum values apply to enum and string fields only"));
            return List.of();
        }
        List<String> values = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        JsonNode array = node.path("enum");
        for (int index = 0; index < array.size(); index++) {
            String value = array.get(index).asText();
            if (!seen.add(value)) issues.add(new Issue(at + "/enum/" + index, "enum value '" + value + "' is repeated"));
            values.add(value);
        }
        return values;
    }

    private static void checkConstraints(JsonNode node, String at, FieldType type, List<Issue> issues) {
        boolean text = type == FieldType.STRING;
        boolean numeric = type == FieldType.NUMBER || type == FieldType.INTEGER;
        for (String constraint : List.of("pattern", "min_length", "max_length")) {
            if (node.has(constraint) && !text) {
                issues.add(new Issue(at + "/" + constraint, constraint + " applies to string fields only"));
            }
        }
        for (String constraint : List.of("minimum", "maximum")) {
            if (node.has(constraint) && !numeric) {
                issues.add(new Issue(at + "/" + constraint, constraint + " applies to number and integer fields only"));
            }
        }
        if (text && node.has("pattern")) {
            try {
                Pattern.compile(node.path("pattern").asText());
            } catch (PatternSyntaxException exception) {
                issues.add(new Issue(at + "/pattern", "not a valid regular expression: " + exception.getDescription()));
            }
        }
        if (text && node.has("min_length") && node.has("max_length")
                && node.path("min_length").asInt() > node.path("max_length").asInt()) {
            issues.add(new Issue(at + "/min_length", "min_length is greater than max_length"));
        }
        if (numeric && node.has("minimum") && node.has("maximum")
                && node.path("minimum").asDouble() > node.path("maximum").asDouble()) {
            issues.add(new Issue(at + "/minimum", "minimum is greater than maximum"));
        }
    }

    private static BusinessKey businessKey(JsonNode node, Map<String, Field> fields, List<Issue> issues) {
        if (node.hasNonNull("from_start_input")) {
            return new BusinessKey(null, List.of(), node.path("from_start_input").asText());
        }
        String template = node.path("template").asText();
        String at = "/business_key/template";
        List<KeyPart> parts = new ArrayList<>();
        Matcher matcher = PLACEHOLDER.matcher(template);
        int last = 0;
        int sequences = 0;
        int placeholders = 0;
        int literalLength = 0;
        while (matcher.find()) {
            literalLength += literal(template.substring(last, matcher.start()), parts, at, issues);
            String inner = matcher.group(1).strip();
            placeholders++;
            Matcher sequence = SEQUENCE.matcher(inner);
            if (sequence.matches()) {
                int digits = Integer.parseInt(sequence.group(1));
                if (digits < 1 || digits > 12) {
                    issues.add(new Issue(at, "${seq:" + digits + "} must use 1 to 12 digits"));
                }
                if (++sequences > 1) issues.add(new Issue(at, "a template may use ${seq:N} once"));
                parts.add(new Sequence(digits));
                literalLength += digits;
            } else if (FIELD_REF.matcher(inner).matches()) {
                Field field = fields.get(inner);
                if (field == null) {
                    issues.add(new Issue(at, "${" + inner + "} names no declared field"));
                } else {
                    if (!field.type().keyable()) {
                        issues.add(new Issue(at, "${" + inner + "} is a " + field.type().wireName()
                                + " field; a business key may use string, number, integer, enum or date fields"));
                    }
                    if (!field.required()) {
                        issues.add(new Issue(at, "${" + inner + "} must be a required field: a business key"
                                + " cannot be built from a missing value"));
                    }
                    if (field.classification() == Classification.PII) {
                        issues.add(new Issue(at, "${" + inner + "} is a pii field: a business key is immutable"
                                + " and cannot be erased, so it must not contain personal data"));
                    }
                }
                parts.add(new FieldRef(inner));
            } else {
                issues.add(new Issue(at, "${" + inner + "} is neither a field name nor seq:N"));
            }
            last = matcher.end();
        }
        literalLength += literal(template.substring(last), parts, at, issues);
        if (placeholders == 0) {
            issues.add(new Issue(at, "a template needs at least one ${field} or ${seq:N}, otherwise every"
                    + " entity would get the same key"));
        }
        if (literalLength > MAX_LITERAL_KEY_LENGTH) {
            issues.add(new Issue(at, "literals and sequence alone exceed " + MAX_LITERAL_KEY_LENGTH + " characters"));
        }
        return new BusinessKey(template, parts, null);
    }

    private static int literal(String text, List<KeyPart> parts, String at, List<Issue> issues) {
        if (text.isEmpty()) return 0;
        if (text.contains("${") || text.contains("}") || !LITERAL.matcher(text).matches()) {
            issues.add(new Issue(at, "literal '" + text + "' may only use letters, digits and . _ / -"));
        }
        parts.add(new Literal(text));
        return text.length();
    }

    private static ChangePolicy change(JsonNode node, Map<String, Field> fields, List<Issue> issues) {
        JsonNode defaults = node.path("defaults");
        Approvals approvals = approvals(defaults.path("approvals"), ChangePolicy.DEFAULT_APPROVALS);
        int sensitiveNeed = defaults.hasNonNull("sensitive_fields_need")
                ? defaults.path("sensitive_fields_need").asInt()
                : Math.max(ChangePolicy.DEFAULT_SENSITIVE_FIELDS_NEED, approvals.min());
        if (sensitiveNeed < approvals.min()) {
            issues.add(new Issue("/change/defaults/sensitive_fields_need", "sensitive_fields_need ("
                    + sensitiveNeed + ") is lower than approvals.min (" + approvals.min()
                    + "); a sensitive change may only need more approvals, never fewer"));
        }
        List<ChangeProcess> processes = new ArrayList<>();
        Set<String> keys = new HashSet<>();
        JsonNode array = node.path("processes");
        for (int index = 0; index < array.size(); index++) {
            JsonNode process = array.get(index);
            String at = "/change/processes/" + index;
            String key = process.path("key").asText();
            if (!keys.add(key)) issues.add(new Issue(at + "/key", "change process '" + key + "' is listed twice"));
            List<String> allowed = new ArrayList<>();
            Set<String> seen = new HashSet<>();
            JsonNode names = process.path("fields");
            for (int position = 0; position < names.size(); position++) {
                String name = names.get(position).asText();
                if (!fields.containsKey(name)) {
                    issues.add(new Issue(at + "/fields/" + position, "change process '" + key
                            + "' names field '" + name + "' which this type does not declare"));
                } else if (!seen.add(name)) {
                    issues.add(new Issue(at + "/fields/" + position, "field '" + name + "' is repeated"));
                }
                allowed.add(name);
            }
            processes.add(new ChangeProcess(key, process.path("description").asText(null), allowed,
                    process.has("approvals") ? approvals(process.path("approvals"), approvals) : approvals));
        }
        return new ChangePolicy(approvals, sensitiveNeed, processes);
    }

    private static Approvals approvals(JsonNode node, Approvals fallback) {
        if (node.isMissingNode() || node.isNull()) return fallback;
        return new Approvals(node.hasNonNull("min") ? node.path("min").asInt() : fallback.min(),
                node.hasNonNull("four_eyes") ? node.path("four_eyes").asBoolean() : fallback.fourEyes());
    }

    private static List<Issue> dedupe(List<Issue> issues) {
        return issues.stream().distinct().toList();
    }

    private static JsonSchema loadSchema() {
        try (InputStream stream = EntityTypeDocument.class.getClassLoader().getResourceAsStream(SCHEMA_RESOURCE)) {
            if (stream == null) throw new IllegalStateException("Missing " + SCHEMA_RESOURCE + " on the classpath");
            JsonNode document = new ObjectMapper().readTree(stream);
            return JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012).getSchema(document,
                    SchemaValidatorsConfig.builder().pathType(PathType.JSON_POINTER).build());
        } catch (IOException exception) {
            throw new UncheckedIOException("Cannot read " + SCHEMA_RESOURCE, exception);
        }
    }
}
