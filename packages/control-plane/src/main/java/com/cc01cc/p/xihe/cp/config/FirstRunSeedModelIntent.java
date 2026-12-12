package com.cc01cc.p.xihe.cp.config;

import com.cc01cc.p.xihe.cp.provider.ProviderCatalogService;
import tools.jackson.databind.JsonNode;
import java.util.Optional;
import java.util.Set;
import java.util.LinkedHashSet;

final class FirstRunSeedModelIntent {
    record Intent(String provider, String model) {
        boolean pendingBinding() {
            return provider == null && model == null;
        }
        static Intent pending() {
            return new Intent(null, null);
        }
    }
    private FirstRunSeedModelIntent() {
    }
    static Intent fromCatalog(ProviderCatalogService catalog, String providerId) {
        return resolve(providerId, catalog.require(providerId));
    }
    static Intent resolve(String providerId, JsonNode definition) {
        if (providerId == null || providerId.isBlank() || definition == null) {
            return Intent.pending();
        }
        return firstModelId(definition)
                .map(model -> new Intent(providerId.trim(), model))
                .orElseGet(Intent::pending);
    }
    static Set<String> modelIds(JsonNode definition) {
        Set<String> ids = new LinkedHashSet<>();
        if (definition == null) {
            return ids;
        }
        collect(definition.get("defaultModel"), ids);
        collect(definition.get("models"), ids);
        JsonNode pairs = definition.get("supportedApiTypes");
        if (pairs != null && pairs.isArray()) {
            for (JsonNode pair : pairs) {
                collect(pair.get("defaultModel"), ids);
                collect(pair.get("models"), ids);
            }
        }
        return ids;
    }
    private static Optional<String> firstModelId(JsonNode definition) {
        return modelIds(definition).stream().findFirst();
    }
    private static void collect(JsonNode node, Set<String> ids) {
        if (node == null || node.isNull() || node.isMissingNode()) {
            return;
        }
        if (node.isTextual()) {
            add(ids, node.asText());
            return;
        }
        if (node.isArray()) {
            for (JsonNode entry : node) {
                collect(entry, ids);
            }
            return;
        }
        if (node.isObject()) {
            for (String field : new String[] {"id", "model", "name"}) {
                JsonNode value = node.get(field);
                if (value != null && value.isTextual()) {
                    add(ids, value.asText());
                    return;
                }
            }
        }
    }
    private static void add(Set<String> ids, String value) {
        if (value != null && !value.isBlank()) {
            ids.add(value.trim());
        }
    }
}
