package com.cc01cc.p.xihe.cp.config;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * task-1537: {@code type} + {@code constraint} evaluation over the {@code config_keys} declaration
 * table. This is the only write-path validator for config values; {@code config-schemas/*.json} is
 * no longer consulted (it stays as the UI codegen / structure-example source).
 *
 * <p>Split out of {@link ConfigKeyRegistry} to keep that file under the project's 500-line gate and
 * to make "parse one row" separate from "evaluate one write".</p>
 */
final class ConfigKeyValueValidator {

    private static final Set<String> CONSTRAINT_FIELDS = Set.of(
            "min", "max", "enum", "pattern", "allowlist", "locked", "mode", "unit");

    private final ConfigKeyRegistry registry;
    private final ObjectMapper objectMapper;

    ConfigKeyValueValidator(ConfigKeyRegistry registry, ObjectMapper objectMapper) {
        this.registry = registry;
        this.objectMapper = objectMapper;
    }

    /**
     * Parses one {@code constraint} object and validates every member's JSON type. A violation is
     * recorded as {@code <key>: constraint.<field> ...} so startup names both the key and the
     * offending field; parsing continues so one boot reports every row.
     */
    ConfigKeyRegistry.Constraint parse(String text, String key, List<String> problems) {
        if (text == null || text.isBlank()) {
            return new ConfigKeyRegistry.Constraint(null, null, null, null, null, null, "reject", null);
        }
        JsonNode node = readJson(text, key + ".constraint");
        if (!node.isObject()) {
            problems.add(key + ": constraint must be a JSON object");
            return new ConfigKeyRegistry.Constraint(null, null, null, null, null, null, "reject", null);
        }
        node.fieldNames().forEachRemaining(field -> {
            if (!CONSTRAINT_FIELDS.contains(field)) {
                problems.add(key + ": unknown constraint field " + field);
            }
        });

        BigDecimal min = readNumeric(node, "min", key, problems);
        BigDecimal max = readNumeric(node, "max", key, problems);
        List<String> enumValues = readStringArray(node, "enum", key, problems);
        List<String> allowlist = readStringArray(node, "allowlist", key, problems);

        String pattern = null;
        if (node.has("pattern")) {
            if (!node.path("pattern").isTextual()) {
                problems.add(key + ": constraint.pattern must be a string");
            } else {
                pattern = node.path("pattern").asText();
                try {
                    Pattern.compile(pattern);
                } catch (PatternSyntaxException invalid) {
                    problems.add(key + ": constraint.pattern does not compile: " + invalid.getDescription());
                }
            }
        }

        String locked = null;
        if (node.has("locked")) {
            if (!node.path("locked").isTextual()) {
                problems.add(key + ": constraint.locked must be a string");
            } else {
                locked = node.path("locked").asText();
            }
        }

        String mode = "reject";
        if (node.has("mode")) {
            if (!node.path("mode").isTextual()) {
                problems.add(key + ": constraint.mode must be a string");
            } else {
                mode = node.path("mode").asText();
                if (!"reject".equals(mode) && !"clamp".equals(mode)) {
                    problems.add(key + ": constraint.mode must be reject or clamp (got " + mode + ")");
                }
            }
        }

        String unit = null;
        if (node.has("unit")) {
            if (!node.path("unit").isTextual()) {
                problems.add(key + ": constraint.unit must be a string");
            } else {
                unit = node.path("unit").asText();
            }
        }

        return new ConfigKeyRegistry.Constraint(min, max, enumValues, pattern, allowlist, locked, mode, unit);
    }

    /**
     * Returns one message per violation; empty means the entry set satisfies every declared
     * {@code type} and {@code constraint}. Container values arrive as JSON text (decision #24).
     * Nested declarations such as {@code model-config.defaults.softThresholdPct} are checked at the
     * matching path inside the parsed parent object.
     */
    List<String> validateEntries(String domain, Map<String, String> entries) {
        List<String> problems = new ArrayList<>();
        if (entries == null) {
            return problems;
        }
        for (Map.Entry<String, String> entry : entries.entrySet()) {
            String topLevel = entry.getKey();
            ConfigKeyRegistry.KeyDecl parent = registry.declaration(domain, topLevel);
            if (parent == null) {
                problems.add(domain + "." + topLevel + ": key is not declared in config_keys");
                continue;
            }
            String raw = entry.getValue();
            if (raw == null || raw.isBlank()) {
                continue; // blank = cleared; the declared default applies
            }
            JsonNode value = parseEntryValue(raw);
            if (value == null) {
                problems.add(parent.key() + ": value is not valid JSON");
                continue;
            }
            validateValue(parent, value, problems);

            List<ConfigKeyRegistry.KeyDecl> children = new ArrayList<>();
            for (ConfigKeyRegistry.KeyDecl row : registry.rows(domain)) {
                if (row != parent && row.topLevelKey().equals(topLevel)) {
                    children.add(row);
                }
            }
            if (!children.isEmpty() && value.isObject()) {
                for (ConfigKeyRegistry.KeyDecl child : children) {
                    String path = child.key().substring(domain.length() + topLevel.length() + 2);
                    JsonNode leaf = value.at("/" + path.replace('.', '/'));
                    if (leaf.isMissingNode() || leaf.isNull()) {
                        continue; // absent leaf falls back to its declared default
                    }
                    validateValue(child, leaf, problems);
                }
            }
        }
        return problems;
    }

    private JsonNode parseEntryValue(String raw) {
        String trimmed = raw.trim();
        if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
            try {
                return objectMapper.readTree(trimmed);
            } catch (Exception malformed) {
                return null;
            }
        }
        return objectMapper.getNodeFactory().textNode(raw);
    }

    private void validateValue(ConfigKeyRegistry.KeyDecl decl, JsonNode value, List<String> problems) {
        String key = decl.key();
        if (!typeMatches(decl.type(), value)) {
            problems.add(key + ": expected " + decl.type() + " but got " + jsonTypeName(value));
            return;
        }
        problems.addAll(constraintProblems(key, decl.type(), decl.constraint(), value));
    }

    private boolean typeMatches(String type, JsonNode value) {
        return switch (type) {
            case "int" -> value.isIntegralNumber()
                    || (value.isTextual() && value.asText().matches("^-?(0|[1-9][0-9]*)$"));
            case "number" -> value.isNumber()
                    || (value.isTextual() && value.asText().matches("^-?(0|[1-9][0-9]*)(\\.[0-9]+)?$"));
            case "bool" -> value.isBoolean()
                    || (value.isTextual() && ("true".equals(value.asText()) || "false".equals(value.asText())));
            case "json" -> value.isObject();
            case "array" -> value.isArray();
            case "string", "enum", "secret-ref" -> value.isTextual() || value.isNumber() || value.isBoolean();
            default -> true;
        };
    }

    private String jsonTypeName(JsonNode value) {
        if (value.isArray()) {
            return "array";
        }
        if (value.isObject()) {
            return "object";
        }
        if (value.isNumber()) {
            return value.isIntegralNumber() ? "integer" : "number";
        }
        if (value.isBoolean()) {
            return "boolean";
        }
        if (value.isNull()) {
            return "null";
        }
        return "string";
    }

    private List<String> constraintProblems(String key, String type, ConfigKeyRegistry.Constraint constraint,
                                            JsonNode value) {
        List<String> problems = new ArrayList<>();
        if (constraint == null) {
            return problems;
        }
        if (constraint.enumValues() != null && !constraint.enumValues().isEmpty()) {
            if (value.isArray()) {
                for (JsonNode item : value) {
                    if (item.isTextual() && !constraint.enumValues().contains(item.asText())) {
                        problems.add(key + ": " + item.asText() + " is not one of " + constraint.enumValues());
                    }
                }
            } else if (!constraint.enumValues().contains(value.asText())) {
                problems.add(key + ": " + value.asText() + " is not one of " + constraint.enumValues());
            }
        }
        if (constraint.pattern() != null) {
            Pattern pattern = Pattern.compile(constraint.pattern());
            if (value.isArray()) {
                for (JsonNode item : value) {
                    if (item.isTextual() && !pattern.matcher(item.asText()).matches()) {
                        problems.add(key + ": item " + item.asText() + " does not match " + constraint.pattern());
                    }
                }
            } else if (!pattern.matcher(value.asText()).matches()) {
                problems.add(key + ": value does not match " + constraint.pattern());
            }
        }
        if (constraint.allowlist() != null && !constraint.allowlist().isEmpty() && value.isArray()) {
            for (JsonNode item : value) {
                if (item.isTextual() && !constraint.allowlist().contains(item.asText())) {
                    problems.add(key + ": " + item.asText() + " is not in the allowlist");
                }
            }
        }
        if (constraint.max() != null && value.isArray() && value.size() > constraint.max().intValue()) {
            problems.add(key + ": array has " + value.size() + " items, max is " + constraint.max().intValue());
        }
        BigDecimal numeric = numericValue(type, value);
        if (numeric != null) {
            if (constraint.min() != null && numeric.compareTo(constraint.min()) < 0) {
                problems.add(key + ": " + numeric.toPlainString() + " is below min " + constraint.min().toPlainString());
            }
            if (constraint.max() != null && !value.isArray()
                    && numeric.compareTo(constraint.max()) > 0) {
                problems.add(key + ": " + numeric.toPlainString() + " is above max " + constraint.max().toPlainString());
            }
        }
        return problems;
    }

    private BigDecimal numericValue(String type, JsonNode value) {
        if (value.isNumber()) {
            return value.decimalValue();
        }
        if (("number".equals(type) || "int".equals(type)) && value.isTextual()) {
            try {
                return new BigDecimal(value.asText());
            } catch (NumberFormatException notNumeric) {
                return null;
            }
        }
        return null;
    }

    private BigDecimal readNumeric(JsonNode node, String field, String key, List<String> problems) {
        if (!node.has(field)) {
            return null;
        }
        if (!node.path(field).isNumber()) {
            problems.add(key + ": constraint." + field + " must be a number");
            return null;
        }
        return node.path(field).decimalValue();
    }

    private List<String> readStringArray(JsonNode node, String field, String key, List<String> problems) {
        if (!node.has(field)) {
            return null;
        }
        if (!node.path(field).isArray()) {
            problems.add(key + ": constraint." + field + " must be an array");
            return null;
        }
        List<String> values = new ArrayList<>();
        for (JsonNode item : node.path(field)) {
            if (!item.isTextual()) {
                problems.add(key + ": constraint." + field + " entries must be strings");
                continue;
            }
            values.add(item.asText());
        }
        return values;
    }

    private JsonNode readJson(String text, String key) {
        try {
            return objectMapper.readTree(text);
        } catch (Exception malformed) {
            throw new IllegalStateException(key + ": invalid JSON in config_keys", malformed);
        }
    }
}
