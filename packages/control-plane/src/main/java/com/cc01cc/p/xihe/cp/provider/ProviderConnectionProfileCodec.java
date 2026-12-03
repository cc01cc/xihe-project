package com.cc01cc.p.xihe.cp.provider;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

@Component
public class ProviderConnectionProfileCodec {

    private static final Set<String> DOCUMENT_FIELDS =
            Set.of("schemaVersion", "endpoint", "capability", "transportHeaders");
    private static final Set<String> ENDPOINT_FIELDS = Set.of("mode", "allowlist");
    private static final Set<String> CAPABILITY_FIELDS = Set.of(
            "profile", "chat", "streaming", "tools", "vision", "embedding",
            "evidence", "overrides");
    private static final Set<String> OVERRIDE_FIELDS =
            Set.of("streaming", "tools", "vision");
    private static final Set<String> ENDPOINT_MODES =
            Set.of("legacy", "catalog", "public", "local", "private");

    private final ObjectMapper json;

    public ProviderConnectionProfileCodec(ObjectMapper json) {
        this.json = json;
    }

    public String encode(ProviderConnectionProfileDocument document) {
        validate(document);
        try {
            return json.writeValueAsString(document);
        } catch (com.fasterxml.jackson.core.JsonProcessingException invalid) {
            throw new IllegalArgumentException("Provider profile cannot be encoded", invalid);
        }
    }

    public ProviderConnectionProfileDocument decode(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("Provider profile is empty");
        }
        try {
            return fromTree(json.readTree(raw));
        } catch (com.fasterxml.jackson.core.JsonProcessingException invalid) {
            throw new IllegalArgumentException("Provider profile is not valid JSON", invalid);
        }
    }

    public void validate(ProviderConnectionProfileDocument document) {
        if (document == null) {
            throw new IllegalArgumentException("Provider profile is required");
        }
        if (document.schemaVersion() != ProviderConnectionProfileDocument.SCHEMA_VERSION) {
            throw new IllegalArgumentException("Unsupported provider profile schemaVersion");
        }
        validateEndpoint(document.endpoint());
        validateCapability(document.capability());
        ProviderTransportHeaders.withCustom(Map.of(), document.transportHeaders());
    }

    private ProviderConnectionProfileDocument fromTree(JsonNode root) {
        requireObject(root, "profile");
        requireExactFields(root, DOCUMENT_FIELDS, DOCUMENT_FIELDS, "profile");
        int schemaVersion = requireInt(root, "schemaVersion");

        JsonNode endpointNode = requireObject(root.get("endpoint"), "endpoint");
        requireExactFields(endpointNode, ENDPOINT_FIELDS, ENDPOINT_FIELDS, "endpoint");
        ProviderConnectionProfileDocument.Endpoint endpoint =
                new ProviderConnectionProfileDocument.Endpoint(
                        requireText(endpointNode, "mode"),
                        requireStringArray(endpointNode.get("allowlist"), "endpoint.allowlist"));

        JsonNode capabilityNode = requireObject(root.get("capability"), "capability");
        requireExactFields(capabilityNode, CAPABILITY_FIELDS, CAPABILITY_FIELDS, "capability");
        JsonNode overridesNode = requireObject(capabilityNode.get("overrides"), "capability.overrides");
        requireExactFields(overridesNode, OVERRIDE_FIELDS, Set.of(), "capability.overrides");
        ProviderConnectionProfileDocument.CapabilityOverrides overrides =
                new ProviderConnectionProfileDocument.CapabilityOverrides(
                        optionalBoolean(overridesNode, "streaming"),
                        optionalBoolean(overridesNode, "tools"),
                        optionalBoolean(overridesNode, "vision"));
        ProviderConnectionProfileDocument.Capability capability =
                new ProviderConnectionProfileDocument.Capability(
                        requireText(capabilityNode, "profile"),
                        requireBoolean(capabilityNode, "chat"),
                        requireBoolean(capabilityNode, "streaming"),
                        requireBoolean(capabilityNode, "tools"),
                        requireBoolean(capabilityNode, "vision"),
                        requireBoolean(capabilityNode, "embedding"),
                        requireText(capabilityNode, "evidence"),
                        overrides);

        JsonNode headerNode = requireObject(root.get("transportHeaders"), "transportHeaders");
        Map<String, String> headers = new LinkedHashMap<>();
        headerNode.fields().forEachRemaining(entry -> {
            if (!entry.getValue().isTextual()) {
                throw new IllegalArgumentException(
                        "transportHeaders values must be strings: " + entry.getKey());
            }
            headers.put(entry.getKey(), entry.getValue().asText());
        });

        ProviderConnectionProfileDocument document = new ProviderConnectionProfileDocument(
                schemaVersion, endpoint, capability, headers);
        validate(document);
        return document;
    }

    private static void validateEndpoint(ProviderConnectionProfileDocument.Endpoint endpoint) {
        if (endpoint == null || endpoint.mode() == null
                || !ENDPOINT_MODES.contains(endpoint.mode())) {
            throw new IllegalArgumentException("Unsupported provider endpoint mode");
        }
        if (endpoint.allowlist().size() > 32) {
            throw new IllegalArgumentException("Provider endpoint allowlist is too large");
        }
        if (("local".equals(endpoint.mode()) || "private".equals(endpoint.mode()))
                && endpoint.allowlist().isEmpty()) {
            throw new IllegalArgumentException(
                    "Local/private provider endpoints require an explicit allowlist");
        }
        Set<String> unique = new LinkedHashSet<>();
        for (String authority : endpoint.allowlist()) {
            requireAuthority(authority);
            if (!unique.add(authority)) {
                throw new IllegalArgumentException(
                        "Provider endpoint allowlist contains a duplicate authority");
            }
        }
    }

    private static void validateCapability(ProviderConnectionProfileDocument.Capability capability) {
        if (capability == null || capability.profile() == null
                || capability.profile().isBlank() || capability.profile().length() > 128) {
            throw new IllegalArgumentException("Provider capability profile is invalid");
        }
        if (capability.evidence() == null || capability.evidence().isBlank()) {
            throw new IllegalArgumentException("Provider capability evidence is required");
        }
        if (capability.overrides().hasValues() && capability.evidence().startsWith("V244_LEGACY")) {
            throw new IllegalArgumentException(
                    "Legacy provider capability cannot carry an override");
        }
        if (capability.tools() && !capability.chat()) {
            throw new IllegalArgumentException(
                    "Provider tools capability requires a chat API Type");
        }
    }

    private static void requireAuthority(String authority) {
        if (authority == null || authority.isBlank() || authority.length() > 255) {
            throw new IllegalArgumentException("Provider endpoint authority is invalid");
        }
        URI uri;
        try {
            uri = URI.create("https://" + authority);
        } catch (IllegalArgumentException invalid) {
            throw new IllegalArgumentException("Provider endpoint authority is invalid", invalid);
        }
        if (uri.getHost() == null
                || uri.getUserInfo() != null
                || uri.getQuery() != null
                || uri.getFragment() != null
                || (uri.getPath() != null && !uri.getPath().isBlank())) {
            throw new IllegalArgumentException("Provider endpoint authority is invalid");
        }
    }

    private static JsonNode requireObject(JsonNode node, String field) {
        if (node == null || !node.isObject()) {
            throw new IllegalArgumentException(field + " must be an object");
        }
        return node;
    }

    private static void requireExactFields(
            JsonNode node, Set<String> allowed, Set<String> required, String field) {
        List<String> unknown = new ArrayList<>();
        node.fieldNames().forEachRemaining(name -> {
            if (!allowed.contains(name)) {
                unknown.add(name);
            }
        });
        if (!unknown.isEmpty()) {
            throw new IllegalArgumentException(
                    field + " contains unknown fields: " + String.join(", ", unknown));
        }
        for (String fieldName : required) {
            if (!node.has(fieldName)) {
                throw new IllegalArgumentException(field + " is missing " + fieldName);
            }
        }
    }

    private static String requireText(JsonNode node, String field) {
        JsonNode value = node.get(field);
        if (value == null || !value.isTextual() || value.asText().isBlank()) {
            throw new IllegalArgumentException(field + " must be a non-blank string");
        }
        return value.asText();
    }

    private static boolean requireBoolean(JsonNode node, String field) {
        JsonNode value = node.get(field);
        if (value == null || !value.isBoolean()) {
            throw new IllegalArgumentException(field + " must be a boolean");
        }
        return value.asBoolean();
    }

    private static Boolean optionalBoolean(JsonNode node, String field) {
        JsonNode value = node.get(field);
        if (value == null || value.isNull()) {
            return null;
        }
        if (!value.isBoolean()) {
            throw new IllegalArgumentException(field + " must be a boolean");
        }
        return value.asBoolean();
    }

    private static int requireInt(JsonNode node, String field) {
        JsonNode value = node.get(field);
        if (value == null || !value.isInt()) {
            throw new IllegalArgumentException(field + " must be an integer");
        }
        return value.asInt();
    }

    private static List<String> requireStringArray(JsonNode node, String field) {
        if (node == null || !node.isArray()) {
            throw new IllegalArgumentException(field + " must be an array");
        }
        List<String> values = new ArrayList<>();
        for (JsonNode value : node) {
            if (!value.isTextual() || value.asText().isBlank()) {
                throw new IllegalArgumentException(field + " entries must be strings");
            }
            values.add(value.asText());
        }
        return List.copyOf(values);
    }
}
