package com.abada.engine.entity;

import com.fasterxml.jackson.databind.JsonNode;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.List;

/**
 * The JSON Canonicalization Scheme (RFC 8785) used to hash Business Entity
 * versions (ADR-004): object members sorted by their UTF-16 code units, no
 * whitespace, strings escaped as ECMAScript {@code JSON.stringify} does, and
 * numbers written as an IEEE 754 double the way ECMAScript prints it.
 *
 * <p>Any verifier with an RFC 8785 library (Java, Go, Python, JavaScript)
 * recomputes the same bytes from the stored JSON, so a version's hash does
 * not depend on how the engine or the database formats it.
 */
public final class CanonicalJson {
    private CanonicalJson() {}

    public static byte[] bytes(JsonNode node) {
        return write(node).getBytes(StandardCharsets.UTF_8);
    }

    public static String write(JsonNode node) {
        StringBuilder out = new StringBuilder();
        append(node, out);
        return out.toString();
    }

    /** Lower-case hex SHA-256 of the canonical form. */
    public static String sha256(JsonNode node) {
        return sha256(bytes(node));
    }

    public static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static void append(JsonNode node, StringBuilder out) {
        if (node == null || node.isNull() || node.isMissingNode()) {
            out.append("null");
        } else if (node.isObject()) {
            List<String> names = new ArrayList<>();
            for (Iterator<String> it = node.fieldNames(); it.hasNext();) names.add(it.next());
            // Java compares strings by UTF-16 code units, which is the order RFC 8785 asks for.
            names.sort(String::compareTo);
            out.append('{');
            for (int index = 0; index < names.size(); index++) {
                if (index > 0) out.append(',');
                string(names.get(index), out);
                out.append(':');
                append(node.get(names.get(index)), out);
            }
            out.append('}');
        } else if (node.isArray()) {
            out.append('[');
            for (int index = 0; index < node.size(); index++) {
                if (index > 0) out.append(',');
                append(node.get(index), out);
            }
            out.append(']');
        } else if (node.isTextual()) {
            string(node.textValue(), out);
        } else if (node.isBoolean()) {
            out.append(node.booleanValue());
        } else if (node.isNumber()) {
            out.append(number(node));
        } else {
            // Binary and POJO nodes never appear in entity content.
            throw new IllegalArgumentException("Cannot canonicalise a " + node.getNodeType() + " JSON value");
        }
    }

    private static String number(JsonNode node) {
        double value = node.isBigDecimal() ? new BigDecimal(node.decimalValue().toString()).doubleValue()
                : node.doubleValue();
        return es6(value);
    }

    /** ECMAScript Number.prototype.toString for a finite double (RFC 8785 section 3.2.2.3). */
    static String es6(double value) {
        if (Double.isNaN(value) || Double.isInfinite(value)) {
            throw new IllegalArgumentException("NaN and Infinity have no JSON form");
        }
        if (value == 0) return "0";
        StringBuilder out = new StringBuilder();
        if (value < 0) {
            out.append('-');
            value = -value;
        }
        // Java 19+ prints the shortest decimal that rounds to the same double, like ECMAScript.
        BigDecimal shortest = new BigDecimal(Double.toString(value)).stripTrailingZeros();
        // Double.toString always keeps two significant digits (4.9E-324); ECMAScript may need only one.
        for (int precision = 1; precision < shortest.precision(); precision++) {
            BigDecimal candidate = shortest.round(new java.math.MathContext(precision,
                    java.math.RoundingMode.HALF_EVEN));
            if (candidate.doubleValue() == value) {
                shortest = candidate.stripTrailingZeros();
                break;
            }
        }
        String digits = shortest.unscaledValue().toString();
        int k = digits.length();
        int n = k - shortest.scale();   // value = 0.digits * 10^n
        if (k <= n && n <= 21) {
            out.append(digits).append("0".repeat(n - k));
        } else if (0 < n && n <= 21) {
            out.append(digits, 0, n).append('.').append(digits, n, k);
        } else if (-6 < n && n <= 0) {
            out.append("0.").append("0".repeat(-n)).append(digits);
        } else {
            int exponent = n - 1;
            out.append(digits.charAt(0));
            if (k > 1) out.append('.').append(digits, 1, k);
            out.append('e').append(exponent >= 0 ? "+" : "-").append(Math.abs(exponent));
        }
        return out.toString();
    }

    private static void string(String value, StringBuilder out) {
        out.append('"');
        for (int index = 0; index < value.length(); index++) {
            char c = value.charAt(index);
            switch (c) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                case '\b' -> out.append("\\b");
                case '\f' -> out.append("\\f");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                default -> {
                    if (c < 0x20) {
                        out.append(String.format("\\u%04x", (int) c));
                    } else {
                        out.append(c);
                    }
                }
            }
        }
        out.append('"');
    }
}
