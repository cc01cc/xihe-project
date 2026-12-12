package com.cc01cc.p.xihe.cp.policy;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class PolicyResourceExtractor {
    private static final Logger log = LoggerFactory.getLogger(PolicyResourceExtractor.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final List<String> SCALAR_KEYS = List.of(
            "path", "file_path", "filePath", "filepath", "source", "destination", "target",
            "cwd", "command", "cmd", "script", "url", "uri");
    private static final List<String> ARRAY_KEYS = List.of("paths", "files", "targets", "urls");
    private static final int MAX_ITEMS = 20;
    private static final int MAX_LENGTH = 2048;
    private static final String INVALID_RESOURCE = "!invalid-resource-scope!";
    private static final List<String> FALLBACK = List.of("*");
    private PolicyResourceExtractor() {
    }
    public static List<String> extract(String mcpBody) {
        JsonNode arguments = argumentsOf(mcpBody);
        if (arguments == null || !arguments.isObject()) {
            return FALLBACK;
        }
        LinkedHashSet<String> resources = new LinkedHashSet<>();
        JsonNode credentialId = arguments.get("credentialId");
        if (credentialId != null && credentialId.isTextual()) {
            String raw = credentialId.textValue().trim();
            if (!raw.isEmpty()) {
                String canonical = raw.startsWith(ToolFaceRegistry.CREDENTIAL_RESOURCE_PREFIX)
                        ? raw
                        : ToolFaceRegistry.CREDENTIAL_RESOURCE_PREFIX + raw;
                add(resources, MAPPER.valueToTree(canonical));
            }
        }
        JsonNode skillId = arguments.get("skill");
        if (skillId != null && skillId.isTextual()) {
            String raw = skillId.textValue().trim();
            if (isCanonicalUuid(raw)) {
                add(resources, MAPPER.valueToTree(ToolFaceRegistry.SKILL_RESOURCE_PREFIX + raw));
            }
        }
        for (String key : SCALAR_KEYS) {
            add(resources, arguments.get(key));
        }
        for (String key : ARRAY_KEYS) {
            JsonNode node = arguments.get(key);
            if (node != null && node.isArray()) {
                node.forEach(item -> add(resources, item));
            }
        }
        JsonNode patches = arguments.get("patches");
        if (patches != null && patches.isArray()) {
            patches.forEach(patch -> add(resources, patch.get("path")));
        }
        return resources.isEmpty() ? FALLBACK : List.copyOf(resources);
    }
    public static boolean hasInvalidResource(List<String> resources) {
        return resources != null && resources.contains(INVALID_RESOURCE);
    }
    private static JsonNode argumentsOf(String mcpBody) {
        if (mcpBody == null || mcpBody.isBlank()) {
            return null;
        }
        try {
            return MAPPER.readTree(mcpBody).path("params").path("arguments");
        } catch (Exception e) {
            log.debug("[POLICY] resource extraction skipped: MCP body is not valid JSON");
            return null;
        }
    }
    private static void add(LinkedHashSet<String> resources, JsonNode node) {
        if (node == null || !node.isTextual() || resources.contains(INVALID_RESOURCE)) {
            return;
        }
        String value = node.asText().trim();
        if (value.isEmpty()) {
            return;
        }
        if (resources.size() >= MAX_ITEMS || value.length() > MAX_LENGTH) {
            resources.add(INVALID_RESOURCE);
            return;
        }
        resources.add(value);
    }
    private static boolean isCanonicalUuid(String value) {
        try {
            return UUID.fromString(value).toString().equals(value.toLowerCase(Locale.ROOT));
        } catch (IllegalArgumentException notAnId) {
            return false;
        }
    }
}
