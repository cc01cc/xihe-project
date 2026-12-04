package com.cc01cc.p.xihe.cp.config;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * task-1859: schema/default projection extracted from {@link ConfigKeyRegistry}, keeping the
 * registry below the project's file-size gate without weakening any declaration check.
 */
final class ConfigKeySchemaSupport {

    private ConfigKeySchemaSupport() {}

    /** Resolves the storage key from the declaration rows themselves (task-1537 item 1). */
    static ConfigKeyRegistry.KeyDecl withResolvedTopLevel(
            List<ConfigKeyRegistry.KeyDecl> rows, ConfigKeyRegistry.KeyDecl row) {
        Set<String> declared = new LinkedHashSet<>();
        rows.forEach(candidate -> declared.add(candidate.key()));
        String domain = row.domain();
        String leaf = row.key().substring(domain.length() + 1);
        String topLevel = leaf;
        int dot = leaf.indexOf('.');
        while (dot >= 0) {
            String prefix = leaf.substring(0, dot);
            if (declared.contains(domain + "." + prefix)) {
                topLevel = prefix;
                break;
            }
            dot = leaf.indexOf('.', dot + 1);
        }
        return new ConfigKeyRegistry.KeyDecl(row.key(), topLevel, row.type(), row.defaultValue(),
                row.constraint(), row.layers(), row.lockable(), row.explicitOnly(),
                row.sessionSurface(), row.sessionOverridable());
    }

    static void validateConstraint(ConfigKeyRegistry.KeyDecl row, List<String> problems) {
        ConfigKeyRegistry.Constraint constraint = row.constraint();
        if (constraint.min() != null && constraint.max() != null
                && constraint.min().compareTo(constraint.max()) > 0) {
            problems.add(row.key() + ": constraint.min is greater than constraint.max");
        }
        if (row.type().equals("enum")
                && (constraint.enumValues() == null || constraint.enumValues().isEmpty())) {
            problems.add(row.key() + ": enum type requires constraint.enum");
        }
        if (row.type().equals("array") && row.topLevelKey().equals("defaultParticipants")
                && (constraint.max() == null || constraint.max().intValue() != 20)) {
            problems.add(row.key() + ": defaultParticipants constraint.max must be 20");
        }
    }

    static Map<String, String> assembleDefaults(
            String domain, List<ConfigKeyRegistry.KeyDecl> declarations, ObjectMapper objectMapper) {
        Map<String, String> flat = new LinkedHashMap<>();
        Map<String, ObjectNode> nested = new LinkedHashMap<>();
        declarations.stream()
                .sorted(Comparator.comparing(ConfigKeyRegistry.KeyDecl::key))
                .forEach(row -> {
                    if (row.defaultValue() == null || row.defaultValue().isNull()) {
                        return;
                    }
                    String leaf = row.key().substring(domain.length() + 1);
                    int dot = leaf.indexOf('.');
                    if (dot < 0) {
                        flat.put(leaf, render(row.defaultValue(), row.type()));
                    } else {
                        String parent = leaf.substring(0, dot);
                        String child = leaf.substring(dot + 1);
                        setPath(nested.computeIfAbsent(parent, ignored -> objectMapper.createObjectNode()),
                                child, row.defaultValue());
                    }
                });
        nested.forEach((key, value) -> flat.put(key, value.toString()));
        return Map.copyOf(flat);
    }

    static JsonNode readJson(String text, String key, ObjectMapper objectMapper) {
        try {
            return objectMapper.readTree(text);
        } catch (Exception malformed) {
            throw new IllegalStateException(key + ": invalid JSON in config_keys", malformed);
        }
    }

    private static void setPath(ObjectNode root, String path, JsonNode value) {
        int dot = path.indexOf('.');
        if (dot < 0) {
            root.set(path, value);
            return;
        }
        String head = path.substring(0, dot);
        JsonNode existing = root.get(head);
        ObjectNode child = existing instanceof ObjectNode object ? object : root.objectNode();
        root.set(head, child);
        setPath(child, path.substring(dot + 1), value);
    }

    private static String render(JsonNode value, String type) {
        return switch (type) {
            case "json", "array" -> value.toString();
            case "int" -> value.asLong() + "";
            case "number" -> value.decimalValue().stripTrailingZeros().toPlainString();
            case "bool" -> value.asBoolean() + "";
            default -> value.asText();
        };
    }
}
