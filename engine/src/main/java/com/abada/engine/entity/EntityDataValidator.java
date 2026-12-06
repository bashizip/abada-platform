package com.abada.engine.entity;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Turns the values a mapping produced into entity data and checks them
 * against the pinned Entity Type: type, required, enum, pattern, lengths,
 * bounds, object sub-fields (unknown keys refused: the type is an
 * allow-list) and list items. Dates become {@code yyyy-MM-dd}, date-times ISO
 * 8601 in UTC, files their reference {@code {fileId, name, contentType, size,
 * sha256}} (never bytes). Integers must stay within ±2^53 so every JSON
 * reader, and the RFC 8785 hash, sees the same number.
 *
 * <p>Works on the type's stored JSON, so every constraint the B1 schema
 * accepts is enforced without a second model of it.
 */
final class EntityDataValidator {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final JsonNodeFactory NODES = JsonNodeFactory.instance;
    private static final BigDecimal MAX_SAFE = BigDecimal.valueOf(9_007_199_254_740_992L);

    /** Problems found, as {@code field: message}. */
    static final class Invalid extends RuntimeException {
        private final List<String> problems;

        Invalid(List<String> problems) {
            super(String.join("; ", problems));
            this.problems = List.copyOf(problems);
        }

        List<String> problems() {
            return problems;
        }
    }

    private EntityDataValidator() {}

    /**
     * @param fields the type's {@code fields} array
     * @param values field name to mapped value (null when the expression gave nothing)
     */
    static ObjectNode data(JsonNode fields, Map<String, Object> values) {
        List<String> problems = new ArrayList<>();
        ObjectNode data = object(fields, values, "", problems);
        if (!problems.isEmpty()) throw new Invalid(problems);
        return data;
    }

    private static ObjectNode object(JsonNode fields, Map<?, ?> values, String prefix, List<String> problems) {
        ObjectNode out = NODES.objectNode();
        Set<String> declared = new HashSet<>();
        for (JsonNode field : fields) {
            String name = field.path("name").asText();
            declared.add(name);
            Object value = values.get(name);
            if (value == null) {
                if (field.path("required").asBoolean(false)) problems.add(prefix + name + ": is required");
                continue;
            }
            JsonNode converted = value(field, value, prefix + name, problems);
            if (converted != null) out.set(name, converted);
        }
        for (Object key : values.keySet()) {
            if (!declared.contains(String.valueOf(key))) {
                problems.add(prefix + key + ": is not a declared field");
            }
        }
        return out;
    }

    private static JsonNode value(JsonNode field, Object value, String at, List<String> problems) {
        String type = field.path("type").asText();
        switch (type) {
            case "string", "enum" -> {
                if (!(value instanceof CharSequence)) return wrong(at, type, value, problems);
                String text = value.toString();
                if (field.has("enum") && !contains(field.path("enum"), text)) {
                    problems.add(at + ": '" + text + "' is not one of " + field.path("enum"));
                }
                if (field.has("pattern") && !Pattern.compile(field.path("pattern").asText()).matcher(text).find()) {
                    problems.add(at + ": does not match " + field.path("pattern").asText());
                }
                int length = text.codePointCount(0, text.length());
                if (field.has("min_length") && length < field.path("min_length").asInt()) {
                    problems.add(at + ": is shorter than " + field.path("min_length").asInt());
                }
                if (field.has("max_length") && length > field.path("max_length").asInt()) {
                    problems.add(at + ": is longer than " + field.path("max_length").asInt());
                }
                return NODES.textNode(text);
            }
            case "number", "integer" -> {
                if (!(value instanceof Number number)) return wrong(at, type, value, problems);
                BigDecimal decimal = decimal(number);
                if (decimal == null) {
                    problems.add(at + ": is not a finite number");
                    return null;
                }
                if ("integer".equals(type) && decimal.stripTrailingZeros().scale() > 0) {
                    problems.add(at + ": is not an integer");
                    return null;
                }
                if (decimal.abs().compareTo(MAX_SAFE) > 0) {
                    problems.add(at + ": is outside ±2^53");
                    return null;
                }
                if (field.has("minimum") && decimal.compareTo(field.path("minimum").decimalValue()) < 0) {
                    problems.add(at + ": is below " + field.path("minimum").asText());
                }
                if (field.has("maximum") && decimal.compareTo(field.path("maximum").decimalValue()) > 0) {
                    problems.add(at + ": is above " + field.path("maximum").asText());
                }
                return "integer".equals(type) ? NODES.numberNode(decimal.longValueExact())
                        : NODES.numberNode(decimal.doubleValue());
            }
            case "boolean" -> {
                if (!(value instanceof Boolean flag)) return wrong(at, type, value, problems);
                return NODES.booleanNode(flag);
            }
            case "date" -> {
                String text = value instanceof LocalDate date ? date.toString() : value instanceof CharSequence
                        ? value.toString() : null;
                if (text == null) return wrong(at, type, value, problems);
                try {
                    return NODES.textNode(LocalDate.parse(text).toString());
                } catch (DateTimeParseException exception) {
                    problems.add(at + ": is not a date (yyyy-MM-dd)");
                    return null;
                }
            }
            case "datetime" -> {
                Instant instant = value instanceof Instant given ? given
                        : value instanceof OffsetDateTime offset ? offset.toInstant() : null;
                if (instant == null && value instanceof CharSequence text) {
                    try {
                        instant = OffsetDateTime.parse(text).toInstant();
                    } catch (DateTimeParseException exception) {
                        problems.add(at + ": is not an ISO 8601 date-time with an offset");
                        return null;
                    }
                }
                if (instant == null) return wrong(at, type, value, problems);
                return NODES.textNode(instant.toString());
            }
            case "object" -> {
                if (!(value instanceof Map<?, ?> map)) return wrong(at, type, value, problems);
                return object(field.path("fields"), map, at + ".", problems);
            }
            case "list" -> {
                if (!(value instanceof List<?> list)) return wrong(at, type, value, problems);
                ArrayNode items = NODES.arrayNode();
                for (int index = 0; index < list.size(); index++) {
                    Object item = list.get(index);
                    if (item == null) {
                        problems.add(at + "[" + index + "]: is null");
                        continue;
                    }
                    JsonNode converted = value(field.path("items"), item, at + "[" + index + "]", problems);
                    if (converted != null) items.add(converted);
                }
                return items;
            }
            case "file" -> {
                if (!(value instanceof Map<?, ?> map) || !(map.get("fileId") instanceof CharSequence)
                        || !(map.get("sha256") instanceof CharSequence)) {
                    problems.add(at + ": is not a file reference {fileId, sha256, ...}");
                    return null;
                }
                ObjectNode reference = NODES.objectNode();
                for (String key : List.of("fileId", "name", "contentType", "size", "sha256")) {
                    Object part = map.get(key);
                    if (part != null) reference.set(key, JSON.valueToTree(part));
                }
                return reference;
            }
            default -> {
                problems.add(at + ": unknown field type '" + type + "'");
                return null;
            }
        }
    }

    private static JsonNode wrong(String at, String type, Object value, List<String> problems) {
        problems.add(at + ": expected " + ("enum".equals(type) ? "a string" : "a " + type) + ", got "
                + value.getClass().getSimpleName());
        return null;
    }

    private static boolean contains(JsonNode values, String text) {
        for (JsonNode value : values) {
            if (text.equals(value.asText())) return true;
        }
        return false;
    }

    private static BigDecimal decimal(Number number) {
        if (number instanceof BigDecimal decimal) return decimal;
        if (number instanceof BigInteger integer) return new BigDecimal(integer);
        if (number instanceof Long || number instanceof Integer || number instanceof Short || number instanceof Byte) {
            return BigDecimal.valueOf(number.longValue());
        }
        double value = number.doubleValue();
        if (Double.isNaN(value) || Double.isInfinite(value)) return null;
        return new BigDecimal(Double.toString(value));
    }
}
