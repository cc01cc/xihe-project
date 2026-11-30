package com.cc01cc.p.xihe.cp.service.workspace;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.http.HttpStatus;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The workspace layer of runtime env injection.
 *
 * <p>{@code sandboxSpec.env} is the only storage node. This type deliberately has
 * no second persistence path: create/update normalize a request into this record,
 * merge it into the current sandbox spec, and let
 * {@code WorkspaceExecutionSpecService} update both {@code sandboxSpec} and its hash.</p>
 */
public record WorkspaceEnvDeclaration(Map<String, String> vars, List<SecretRef> secretRefs) {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    public record SecretRef(String key, String credentialId, String field) {
    }

    public WorkspaceEnvDeclaration {
        vars = vars == null ? Map.of() : vars;
        secretRefs = secretRefs == null ? List.of() : secretRefs;
    }

    public static WorkspaceEnvDeclaration empty() {
        return new WorkspaceEnvDeclaration(Map.of(), List.of());
    }

    public boolean isEmpty() {
        return vars.isEmpty() && secretRefs.isEmpty();
    }

    /** Reads the declaration from the current sandbox spec; missing means an empty declaration. */
    public static WorkspaceEnvDeclaration fromSandboxSpec(String sandboxSpecJson) {
        if (sandboxSpecJson == null || sandboxSpecJson.isBlank()) {
            return empty();
        }
        try {
            JsonNode root = MAPPER.readTree(sandboxSpecJson);
            JsonNode env = root == null ? null : root.get("env");
            if (env == null || !env.isObject()) {
                return empty();
            }
            Map<String, String> vars = new LinkedHashMap<>();
            JsonNode storedVars = env.get("vars");
            if (storedVars != null && storedVars.isObject()) {
                storedVars.fields().forEachRemaining(entry ->
                        vars.put(entry.getKey(), entry.getValue() == null
                                || entry.getValue().isNull() ? null : entry.getValue().asText()));
            }
            List<SecretRef> secretRefs = new ArrayList<>();
            JsonNode storedRefs = env.get("secretRefs");
            if (storedRefs != null && storedRefs.isArray()) {
                for (JsonNode ref : storedRefs) {
                    if (!ref.isObject()) {
                        throw invalidStored("secretRefs entries must be objects");
                    }
                    secretRefs.add(new SecretRef(
                            textOrNull(ref, "key"),
                            textOrNull(ref, "credentialId"),
                            textOrNull(ref, "field")));
                }
            }
            return new WorkspaceEnvDeclaration(vars, secretRefs);
        } catch (CpApiException error) {
            throw error;
        } catch (Exception error) {
            throw invalidStored("sandboxSpec.env is not valid JSON");
        }
    }

    /**
     * Replaces only {@code sandboxSpec.env}, preserving every other execution-spec node.
     * The returned JSON is the input to the existing hash/generation updater.
     */
    public String mergeIntoSandboxSpec(String sandboxSpecJson) {
        try {
            ObjectNode root;
            if (sandboxSpecJson == null || sandboxSpecJson.isBlank()) {
                root = MAPPER.createObjectNode();
            } else {
                JsonNode parsed = MAPPER.readTree(sandboxSpecJson);
                if (parsed == null || parsed.isNull()) {
                    root = MAPPER.createObjectNode();
                } else if (parsed.isObject()) {
                    root = (ObjectNode) parsed;
                } else {
                    throw new IllegalStateException("sandboxSpec must be a JSON object");
                }
            }
            ObjectNode env = root.putObject("env");
            ObjectNode storedVars = env.putObject("vars");
            vars.forEach(storedVars::put);
            ArrayNode storedRefs = env.putArray("secretRefs");
            for (SecretRef ref : secretRefs) {
                ObjectNode node = storedRefs.addObject();
                node.put("key", ref.key());
                node.put("credentialId", ref.credentialId());
                node.put("field", ref.field());
            }
            return MAPPER.writeValueAsString(root);
        } catch (Exception error) {
            throw new CpApiException(HttpStatus.INTERNAL_SERVER_ERROR,
                    "WORKSPACE_ENV_SPEC_INVALID",
                    "Workspace runtime env declaration could not be merged into sandboxSpec", error);
        }
    }

    /** Stable fingerprint of the normalized declaration, used by create idempotency. */
    public String canonicalFingerprint() {
        List<String> pairs = new ArrayList<>();
        vars.entrySet().stream().sorted(Map.Entry.comparingByKey())
                .forEach(entry -> pairs.add(entry.getKey() + "\u0000" + entry.getValue()));
        for (SecretRef ref : secretRefs) {
            pairs.add("secret\u0000" + ref.key() + "\u0000" + ref.credentialId() + "\u0000" + ref.field());
        }
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(String.join("\u0001", pairs).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (Exception error) {
            throw new IllegalStateException("SHA-256 unavailable", error);
        }
    }

    private static String textOrNull(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value == null || value.isNull() ? null : value.asText();
    }

    private static CpApiException invalidStored(String detail) {
        return new CpApiException(HttpStatus.INTERNAL_SERVER_ERROR,
                "WORKSPACE_RUNTIME_ENV_INVALID", detail);
    }
}
