package com.cc01cc.xihe.pkg;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Strict standard-JSON reader for the small instance/backup documents. The JDK has no JSON API and
 * the instance format allows no JSONC dialect; this parser deliberately rejects comments, trailing
 * commas, duplicate keys and trailing content.
 */
final class InstanceJson {

    private InstanceJson() {
    }

    static Map<String, Object> parse(String text) {
        if (text == null) {
            throw new IllegalArgumentException("JSON is null");
        }
        if (!text.isEmpty() && text.charAt(0) == '\uFEFF') {
            throw new IllegalArgumentException("JSON must not start with a BOM");
        }
        Parser parser = new Parser(text);
        Object value = parser.value();
        parser.whitespace();
        if (!parser.done()) {
            throw parser.error("trailing content");
        }
        if (!(value instanceof Map<?, ?> map)) {
            throw new IllegalArgumentException("JSON root must be an object");
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> result = (Map<String, Object>) map;
        return result;
    }

    /** Strict reader for a top-level array; the provider catalog is the only such document. */
    static List<Object> parseArray(String text) {
        if (text == null) {
            throw new IllegalArgumentException("JSON is null");
        }
        if (!text.isEmpty() && text.charAt(0) == '\uFEFF') {
            throw new IllegalArgumentException("JSON must not start with a BOM");
        }
        Parser parser = new Parser(text);
        Object value = parser.value();
        parser.whitespace();
        if (!parser.done()) {
            throw parser.error("trailing content");
        }
        if (!(value instanceof List<?> list)) {
            throw new IllegalArgumentException("JSON root must be an array");
        }
        @SuppressWarnings("unchecked")
        List<Object> result = (List<Object>) list;
        return result;
    }

    static Object get(Map<String, Object> object, String key) {
        return object == null ? null : object.get(key);
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> object(Map<String, Object> object, String key) {
        Object value = get(object, key);
        if (!(value instanceof Map<?, ?> map)) {
            throw new IllegalArgumentException("JSON field must be an object: " + key);
        }
        return (Map<String, Object>) map;
    }

    @SuppressWarnings("unchecked")
    static List<Object> array(Map<String, Object> object, String key) {
        Object value = get(object, key);
        if (!(value instanceof List<?> list)) {
            throw new IllegalArgumentException("JSON field must be an array: " + key);
        }
        return (List<Object>) list;
    }

    static String string(Map<String, Object> object, String key) {
        Object value = get(object, key);
        if (!(value instanceof String text)) {
            throw new IllegalArgumentException("JSON field must be a string: " + key);
        }
        return text;
    }

    static String optionalString(Map<String, Object> object, String key) {
        Object value = get(object, key);
        if (value == null) {
            return null;
        }
        if (!(value instanceof String text)) {
            throw new IllegalArgumentException("JSON field must be a string: " + key);
        }
        return text;
    }

    static boolean bool(Map<String, Object> object, String key) {
        Object value = get(object, key);
        if (!(value instanceof Boolean flag)) {
            throw new IllegalArgumentException("JSON field must be a boolean: " + key);
        }
        return flag;
    }

    static long integer(Map<String, Object> object, String key) {
        Object value = get(object, key);
        if (!(value instanceof Long number)) {
            throw new IllegalArgumentException("JSON field must be an integer: " + key);
        }
        return number;
    }

    static String quote(String value) {
        StringBuilder out = new StringBuilder("\"");
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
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
        return out.append('"').toString();
    }

    static String portable(Path path) {
        return path == null ? "" : path.toString().replace('\\', '/');
    }

    static String sha256(String text) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return java.util.HexFormat.of().formatHex(digest.digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException("SHA-256 unavailable", error);
        }
    }

    private static final class Parser {
        private final String text;
        private int index;

        Parser(String text) {
            this.text = text;
        }

        Object value() {
            whitespace();
            if (done()) {
                throw error("expected value");
            }
            return switch (text.charAt(index)) {
                case '{' -> object();
                case '[' -> array();
                case '"' -> string();
                case 't' -> literal("true", Boolean.TRUE);
                case 'f' -> literal("false", Boolean.FALSE);
                case 'n' -> literal("null", null);
                default -> number();
            };
        }

        private Map<String, Object> object() {
            expect('{');
            Map<String, Object> result = new LinkedHashMap<>();
            whitespace();
            if (take('}')) {
                return result;
            }
            while (true) {
                whitespace();
                String key = string();
                whitespace();
                expect(':');
                Object value = value();
                if (result.containsKey(key)) {
                    throw error("duplicate key " + key);
                }
                result.put(key, value);
                whitespace();
                if (take('}')) {
                    return result;
                }
                expect(',');
            }
        }

        private List<Object> array() {
            expect('[');
            List<Object> result = new ArrayList<>();
            whitespace();
            if (take(']')) {
                return result;
            }
            while (true) {
                result.add(value());
                whitespace();
                if (take(']')) {
                    return result;
                }
                expect(',');
            }
        }

        private String string() {
            expect('"');
            StringBuilder out = new StringBuilder();
            while (!done()) {
                char c = text.charAt(index++);
                if (c == '"') {
                    return out.toString();
                }
                if (c != '\\') {
                    if (c < 0x20) {
                        throw error("control character in string");
                    }
                    out.append(c);
                    continue;
                }
                if (done()) {
                    throw error("unterminated escape");
                }
                char escaped = text.charAt(index++);
                switch (escaped) {
                    case '"', '\\', '/' -> out.append(escaped);
                    case 'b' -> out.append('\b');
                    case 'f' -> out.append('\f');
                    case 'n' -> out.append('\n');
                    case 'r' -> out.append('\r');
                    case 't' -> out.append('\t');
                    case 'u' -> {
                        if (index + 4 > text.length()) {
                            throw error("short unicode escape");
                        }
                        String hex = text.substring(index, index + 4);
                        index += 4;
                        try {
                            out.append((char) Integer.parseInt(hex, 16));
                        } catch (NumberFormatException error) {
                            throw error("invalid unicode escape");
                        }
                    }
                    default -> throw error("invalid escape \\" + escaped);
                }
            }
            throw error("unterminated string");
        }

        private Object number() {
            int start = index;
            if (peek('-')) {
                index++;
            }
            if (done()) {
                throw error("invalid number");
            }
            if (text.charAt(index) == '0') {
                index++;
            } else if (Character.isDigit(text.charAt(index))) {
                while (!done() && Character.isDigit(text.charAt(index))) {
                    index++;
                }
            } else {
                throw error("invalid value");
            }
            boolean floatValue = false;
            if (!done() && text.charAt(index) == '.') {
                floatValue = true;
                index++;
                int digits = index;
                while (!done() && Character.isDigit(text.charAt(index))) {
                    index++;
                }
                if (index == digits) {
                    throw error("invalid fraction");
                }
            }
            if (!done() && (text.charAt(index) == 'e' || text.charAt(index) == 'E')) {
                floatValue = true;
                index++;
                if (!done() && (text.charAt(index) == '+' || text.charAt(index) == '-')) {
                    index++;
                }
                int digits = index;
                while (!done() && Character.isDigit(text.charAt(index))) {
                    index++;
                }
                if (index == digits) {
                    throw error("invalid exponent");
                }
            }
            String raw = text.substring(start, index);
            if (floatValue) {
                return Double.parseDouble(raw);
            }
            return Long.parseLong(raw);
        }

        private Object literal(String literal, Object value) {
            if (!text.startsWith(literal, index)) {
                throw error("invalid literal");
            }
            index += literal.length();
            return value;
        }

        private void whitespace() {
            while (!done()) {
                char c = text.charAt(index);
                if (c == ' ' || c == '\t' || c == '\r' || c == '\n') {
                    index++;
                } else {
                    return;
                }
            }
        }

        private void expect(char expected) {
            whitespace();
            if (done() || text.charAt(index) != expected) {
                throw error("expected '" + expected + "'");
            }
            index++;
        }

        private boolean take(char expected) {
            if (!done() && text.charAt(index) == expected) {
                index++;
                return true;
            }
            return false;
        }

        private boolean peek(char expected) {
            return !done() && text.charAt(index) == expected;
        }

        boolean done() {
            return index >= text.length();
        }

        IllegalArgumentException error(String message) {
            return new IllegalArgumentException(message + " at offset " + index);
        }
    }
}
