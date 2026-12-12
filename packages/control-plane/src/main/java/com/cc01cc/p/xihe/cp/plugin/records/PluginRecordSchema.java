package com.cc01cc.p.xihe.cp.plugin.records;

import tools.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

public record PluginRecordSchema(Map<String, Collection> collections) {
    public PluginRecordSchema {
        collections = collections == null ? Map.of() : Map.copyOf(collections);
    }
    public record Collection(String name, Set<String> fields, Map<String, String> types,
            Integer docBytesMax, List<Index> indexes) {
        public Collection {
            fields = fields == null ? Set.of() : Set.copyOf(fields);
            types = types == null ? Map.of() : Map.copyOf(types);
            indexes = indexes == null ? List.of() : List.copyOf(indexes);
        }
        public Collection(String name, Set<String> fields, Integer docBytesMax, List<Index> indexes) {
            this(name, fields, Map.of(), docBytesMax, indexes);
        }
        public boolean declares(String field) {
            return field != null && fields.contains(field);
        }
        public String typeOf(String field) {
            return field == null ? null : types.get(field);
        }
    }
    public record Index(String name, List<String> fields, boolean unique) {
        public Index {
            fields = fields == null ? List.of() : List.copyOf(fields);
        }
    }
    public static PluginRecordSchema from(JsonNode manifest) {
        if (manifest == null) {
            return new PluginRecordSchema(Map.of());
        }
        JsonNode declared = manifest.path("storage").path("collections");
        if (!declared.isArray()) {
            return new PluginRecordSchema(Map.of());
        }
        Map<String, Collection> collections = new LinkedHashMap<>();
        for (JsonNode node : declared) {
            String name = node.path("name").asText("");
            if (name.isEmpty()) {
                continue;
            }
            Set<String> fields = new LinkedHashSet<>();
            Map<String, String> types = new LinkedHashMap<>();
            for (JsonNode field : node.path("fields")) {
                String value = field.path("name").asText("");
                if (!value.isEmpty()) {
                    fields.add(value);
                    String type = field.path("type").asText("");
                    if (!type.isEmpty()) {
                        types.put(value, type);
                    }
                }
            }
            JsonNode declaredBytes = node.path("docBytesMax");
            Integer docBytesMax = declaredBytes.isNumber() ? declaredBytes.asInt() : null;
            List<Index> indexes = new ArrayList<>();
            for (JsonNode index : node.path("indexes")) {
                List<String> indexFields = new ArrayList<>();
                for (JsonNode field : index.path("fields")) {
                    indexFields.add(field.asText(""));
                }
                indexes.add(new Index(index.path("name").asText(""), indexFields,
                        index.path("unique").asBoolean(false)));
            }
            collections.put(name, new Collection(name, fields, types, docBytesMax, indexes));
        }
        return new PluginRecordSchema(collections);
    }
    public Optional<Collection> find(String name) {
        return name == null ? Optional.empty() : Optional.ofNullable(collections.get(name));
    }
}
