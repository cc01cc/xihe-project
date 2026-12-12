package com.cc01cc.p.xihe.cp.plugin;

import tools.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

public record PluginIndexDeclaration(String collection, String name, List<DeclaredField> fields,
        boolean unique) {
    public static final Set<String> FIELD_TYPES = Set.of("string", "number", "boolean", "date");
    public record DeclaredField(String name, String type) {
        public DeclaredField {
            if (name == null || name.isBlank()) {
                throw new IllegalArgumentException("declared field name is required");
            }
            if (type == null || !FIELD_TYPES.contains(type)) {
                throw new IllegalArgumentException("undeclared plugin field type: " + type);
            }
        }
    }
    public PluginIndexDeclaration {
        fields = fields == null ? List.of() : List.copyOf(fields);
    }
    public List<String> fieldNames() {
        List<String> names = new ArrayList<>(fields.size());
        for (DeclaredField field : fields) {
            names.add(field.name());
        }
        return List.copyOf(names);
    }
    public static List<PluginIndexDeclaration> from(JsonNode manifest) {
        if (manifest == null) {
            return List.of();
        }
        JsonNode collections = manifest.path("storage").path("collections");
        if (!collections.isArray()) {
            return List.of();
        }
        List<PluginIndexDeclaration> declarations = new ArrayList<>();
        for (JsonNode collection : collections) {
            String collectionName = collection.path("name").asText("");
            List<DeclaredField> declared = declaredFields(collection.path("fields"));
            if (declared.isEmpty()) {
                continue;
            }
            for (JsonNode index : collection.path("indexes")) {
                List<DeclaredField> fields = referencedFields(index.path("fields"), declared);
                if (fields.isEmpty()) {
                    continue;
                }
                declarations.add(new PluginIndexDeclaration(collectionName,
                        index.path("name").asText(""), fields, index.path("unique").asBoolean(false)));
            }
        }
        return declarations;
    }
    private static List<DeclaredField> declaredFields(JsonNode node) {
        List<DeclaredField> fields = new ArrayList<>();
        if (!node.isArray()) {
            return fields;
        }
        for (JsonNode field : node) {
            String name = field.path("name").asText("");
            String type = field.path("type").asText("");
            if (name.isEmpty() || !FIELD_TYPES.contains(type)) {
                continue;
            }
            fields.add(new DeclaredField(name, type));
        }
        return fields;
    }
    private static List<DeclaredField> referencedFields(JsonNode names, List<DeclaredField> declared) {
        List<DeclaredField> fields = new ArrayList<>();
        if (!names.isArray()) {
            return fields;
        }
        for (JsonNode name : names) {
            DeclaredField match = null;
            for (DeclaredField candidate : declared) {
                if (candidate.name().equals(name.asText(""))) {
                    match = candidate;
                    break;
                }
            }
            if (match == null) {
                return List.of();
            }
            fields.add(match);
        }
        return fields;
    }
}
