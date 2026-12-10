package com.cc01cc.p.xihe.cp.provider;

import tools.jackson.core.json.JsonFactory;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Independent, non-mutating publish/pre-dispatch validation. */
@Service
public class ApiRequestValidator {
    /**
     * PLAN-0632 Gate G-0: scalar slots usable anywhere except the tools array. This set mirrors the
     * Agent registry ({@code xihe_agent.llm.api_request.VARIABLES}) and the shared contract fixture
     * {@code spec/fixtures/xh-variables.json}; both sides test against that fixture, so adding a slot
     * on one side only fails a suite instead of silently diverging.
     *
     * {@code skill_catalog} (PLAN-0628) and {@code agent_memory} (PLAN-0629) are declared before their
     * producers exist: the Agent supplies an empty string until then, and a *missing* value still fails
     * at render time. Declaring them here is what lets a template be authored and published at all.
     */
    // Package-private so ApiRequestXhVariableFixtureTest can assert set equality against the shared
    // fixture; a CP-only slot must fail a test, not silently become authorable-but-unrenderable.
    static final Set<String> SCALARS = Set.of(
            "user_input", "agent_instructions", "skill_catalog", "agent_memory", "model");
    private final ObjectMapper strict = new ObjectMapper(JsonFactory.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build());
    private final ApiInputTypeService types;

    public ApiRequestValidator(ApiInputTypeService types) {
        this.types = types;
    }

    public record Diagnostic(String code, String path, String message) { }
    public record Result(boolean valid, List<Diagnostic> diagnostics) { }

    public Result validate(String type, int version, String source) {
        List<Diagnostic> errors = new ArrayList<>();
        if (!types.contains(type, version)) {
            errors.add(new Diagnostic("API_TYPE_OPERATION_MISMATCH", "$", "A Chat API Type is required"));
            return new Result(false, List.copyOf(errors));
        }
        String operation = types.operation(type, version);
        return switch (operation) {
            case "chat" -> validateChat(type, version, source);
            case "embedding" -> validateEmbedding(source);
            default -> new Result(false, List.of(new Diagnostic(
                    "API_TYPE_OPERATION_UNSUPPORTED", "$",
                    "Template validation does not support API operation: " + operation)));
        };
    }

    private Result validateChat(String type, int version, String source) {
        List<Diagnostic> errors = new ArrayList<>();
        // task-1078 requirement 7: the conversation container comes from the API Type declaration
        // (requestShape), never from a type-name guess. The old rule -- one hard-coded id pair
        // choosing between top-level "messages" and "input" -- accepted a shape the declaration did
        // not name and rejected the declared one: that is the CP half of the cross-layer false-green
        // in task-1070 FIND-1.
        // An undeclarable shape is a hard contract failure, NOT a fallback to "messages" -- a second
        // accepted shape would be requirement 5's forbidden relaxation in another spelling.
        String declaredContainer;
        try {
            declaredContainer = conversationContainer(
                    String.valueOf(types.require(type, version).get("requestShape")));
        } catch (RuntimeException unreadable) {
            return new Result(false, List.of(new Diagnostic("API_TYPE_CONTRACT_INVALID", "$",
                    "requestShape of " + type + "@" + version + " is unreadable: " + unreadable.getMessage())));
        }
        if (declaredContainer == null) {
            return new Result(false, List.of(new Diagnostic("API_TYPE_CONTRACT_INVALID", "$",
                    "requestShape of " + type + "@" + version + " declares no conversation container")));
        }
        final String input = declaredContainer;
        final String shape = types.shape(type, version);
        try {
            JsonNode body = strict.readTree(source == null ? "" : source);
            if (body == null || !body.isObject()) {
                errors.add(new Diagnostic("INVALID_JSON", "$", "Request body must be an object"));
            } else {
                if (!nodeAt(body, input).isArray()) {
                    errors.add(new Diagnostic("INVALID_REQUEST_SHAPE", "$.", input + " must be an array"));
                }
                if (!"${xh.model}".equals(body.path("model").asText())) {
                    errors.add(new Diagnostic("RUNTIME_FIELD_CONFLICT", "$.model", "Use the read-only model slot"));
                }
                if (body.has("tools") && !body.path("tools").isArray()) {
                    errors.add(new Diagnostic("INVALID_REQUEST_SHAPE", "$.tools", "tools must be an array"));
                }
                if (ApiTypeShapes.ANTHROPIC_MESSAGES.equals(shape)
                        && (!body.path("max_tokens").isIntegralNumber() || body.path("max_tokens").asInt() < 1)) {
                    errors.add(new Diagnostic("INVALID_REQUEST_SHAPE", "$.max_tokens", "A positive max_tokens is required"));
                }
                walk(body, body, "$", input, shape, errors);
            }
        } catch (tools.jackson.core.JacksonException e) {
            errors.add(new Diagnostic("INVALID_JSON", "$", "Invalid JSON or duplicate object key"));
        }
        return new Result(errors.isEmpty(), List.copyOf(errors));
    }

    private Result validateEmbedding(String source) {
        try {
            JsonNode body = strict.readTree(source == null ? "" : source);
            if (body == null || !body.isObject()) {
                return new Result(false, List.of(new Diagnostic(
                        "INVALID_REQUEST_SHAPE", "$", "Request body must be an object")));
            }
            return new Result(true, List.of());
        } catch (tools.jackson.core.JacksonException e) {
            return new Result(false, List.of(new Diagnostic(
                    "INVALID_JSON", "$", "Invalid JSON or duplicate object key")));
        }
    }

    private void walk(JsonNode root, JsonNode value, String path, String input, String shape,
                      List<Diagnostic> errors) {
        if (value.isObject()) {
            Iterator<Map.Entry<String, JsonNode>> fields = value.properties().iterator();
            while (fields.hasNext()) {
                var field = fields.next();
                if (!variableTokens(field.getKey(), path, errors).isEmpty()) {
                    errors.add(new Diagnostic("INVALID_VARIABLE_POSITION", path, "Variables cannot occur in object keys"));
                }
                if (Set.of("api_key", "apiKey", "api-key", "apikey", "authorization", "credentials",
                        "credential", "headers", "endpoint", "baseUrl", "baseurl").contains(field.getKey())) {
                    errors.add(new Diagnostic("RUNTIME_FIELD_CONFLICT", path, "Transport and credentials are runtime-owned"));
                }
                String childPath = field.getKey().matches("[a-zA-Z_][a-zA-Z0-9_]*")
                        ? path + "." + field.getKey() : path + "['" + field.getKey() + "']";
                walk(root, field.getValue(), childPath, input, shape, errors);
            }
        } else if (value.isArray()) {
            for (int i = 0; i < value.size(); i++) {
                walk(root, value.get(i), path + "[" + i + "]", input, shape, errors);
            }
        } else if (value.isTextual()) {
            String original = value.asText();
            for (String token : variableTokens(original, path, errors)) {
                String name = token.substring(5, token.length() - 1);
                boolean history = name.equals("conversation_history") && original.equals(token)
                        && path.matches("\\$\\." + Pattern.quote(input) + "\\[\\d+]");
                boolean tools = name.equals("tools") && original.equals(token)
                        && path.matches("\\$\\.tools\\[\\d+]");
                boolean scalar = SCALARS.contains(name) && !path.startsWith("$.tools[")
                        && (!name.equals("model") || (path.equals("$.model") && original.equals(token)));
                boolean rag = name.equals("rag_context") && ragPosition(root, path, shape, input);
                if (!history && !tools && !scalar && !rag) {
                    errors.add(new Diagnostic("INVALID_VARIABLE_POSITION", path, "Unknown variable or invalid slot"));
                }
            }
            if (path.startsWith("$.tools[") && !original.equals("${xh.tools}")) {
                errors.add(new Diagnostic("RUNTIME_FIELD_CONFLICT", path, "Tools must come from authorized tool slots"));
            }
        }
        if (path.matches("\\$\\.tools\\[\\d+]") && !value.isTextual()) {
            errors.add(new Diagnostic("RUNTIME_FIELD_CONFLICT", path, "Literal tools are forbidden"));
        }
    }

    /**
     * task-1078 requirement 7: the declared conversation container of a chat API Type, derived from
     * its {@code requestShape} -- the dotted path whose last segment carries the message array
     * ({@code messages} / {@code contents}), or a bare {@code input} when the declaration addresses
     * the array itself. {@code null} means the declaration cannot drive validation: the caller must
     * fail with {@code API_TYPE_CONTRACT_INVALID}, never fall back to a guessed container, because
     * accepting two shapes is exactly the forbidden relaxation of requirement 5.
     */
    static String conversationContainer(String requestShape) {
        String inputFallback = null;
        for (String raw : requestShape.split(",")) {
            String path = raw.trim();
            if (path.isEmpty()) {
                continue;
            }
            String leaf = path.substring(path.lastIndexOf('.') + 1);
            if (leaf.equals("messages") || leaf.equals("contents")) {
                return path;
            }
            if (path.equals("input")) {
                inputFallback = path;
            }
        }
        return inputFallback;
    }

    /**
     * Follows a declared dotted path. Any non-object step or missing key yields the {@link #MISSING}
     * sentinel, so an absent container reads as "not an array" instead of throwing.
     */
    private static JsonNode nodeAt(JsonNode body, String path) {
        JsonNode node = body;
        for (String segment : path.split("\\.")) {
            if (node == null || !node.isObject()) {
                return MISSING;
            }
            node = node.get(segment);
        }
        return node == null ? MISSING : node;
    }

    /** Indexes into the array a declared path names; out of range yields {@link #MISSING}. */
    private static JsonNode itemAt(JsonNode body, String path, int index) {
        JsonNode array = nodeAt(body, path);
        return array.isArray() && index < array.size() ? array.get(index) : MISSING;
    }

    /** Shared non-array sentinel so a missing container is "invalid shape", never a null dereference. */
    private static final JsonNode MISSING = tools.jackson.databind.node.MissingNode.getInstance();

    /** Left-to-right scanner mirrored by Agent tokenize; never activates nested foreign literals. */
    private List<String> variableTokens(String value, String path, List<Diagnostic> errors) {
        List<String> tokens = new ArrayList<>();
        int cursor = 0;
        while (cursor < value.length()) {
            boolean escaped = value.startsWith("$${", cursor);
            if (!escaped && !value.startsWith("${", cursor)) {
                cursor++;
                continue;
            }
            int start = cursor + (escaped ? 3 : 2);
            int end = value.indexOf('}', start);
            String name = value.substring(start, end < 0 ? value.length() : end);
            boolean xh = name.equals("xh") || name.startsWith("xh.");
            if (!escaped && xh) {
                if (end < 0 || !name.matches("xh\\.[a-z_]+")) {
                    errors.add(new Diagnostic("INVALID_VARIABLE_TOKEN", path, "Malformed xh variable"));
                } else {
                    tokens.add("${" + name + "}");
                }
            }
            cursor = end < 0 ? value.length() : end + 1;
        }
        return tokens;
    }

    /** Uses the same escaped-token consumption as publish validation. */
    public boolean usesRagContext(JsonNode snapshot) {
        if (snapshot == null || snapshot.isNull()) {
            return false;
        }
        String source = snapshot.path("template").path("bodySource").asText("");
        try {
            return containsRag(strict.readTree(source));
        } catch (tools.jackson.core.JacksonException e) {
            throw new IllegalArgumentException("Invalid admission template JSON", e);
        }
    }

    private boolean containsRag(JsonNode node) {
        if (node == null) {
            return false;
        }
        if (node.isTextual()) {
            return variableTokens(node.asText(), "$", new ArrayList<>()).contains("${xh.rag_context}");
        }
        if (node.isObject()) {
            Iterator<String> keys = node.propertyNames().iterator();
            while (keys.hasNext()) {
                if (variableTokens(keys.next(), "$", new ArrayList<>()).contains("${xh.rag_context}")) {
                    return true;
                }
            }
        }
        for (JsonNode child : node) {
            if (containsRag(child)) {
                return true;
            }
        }
        return false;
    }

    /**
     * task-1078 requirement 7: the RAG slot is located inside the DECLARED conversation container
     * ({@code input}, the requestShape path) instead of a hard-coded {@code input}/{@code messages}
     * prefix, so a nested declaration such as {@code input.messages} is reachable and an
     * out-of-declaration literal key can no longer impersonate a content path. The per-type role
     * rules are deliberately unchanged: a shape that never accepted RAG matches neither branch
     * below and still rejects it, which is what the reverse probe in the task-1078 evidence pins.
     */
    private boolean ragPosition(JsonNode root, String path, String shape, String input) {
        String prefix = "\\$\\." + Pattern.quote(input);
        if (ApiTypeShapes.RESPONSES.equals(shape)) {
            Matcher item = Pattern.compile(prefix + "\\[(\\d+)]\\.content").matcher(path);
            if (!item.matches()) {
                return false;
            }
            JsonNode record = itemAt(root, input, Integer.parseInt(item.group(1)));
            return record.path("role").isTextual()
                    && Set.of("user", "assistant", "tool").contains(record.path("role").asText());
        }
        Matcher message = Pattern.compile(prefix + "\\[(\\d+)]\\.content(.*)").matcher(path);
        if (!message.matches()) {
            return false;
        }
        JsonNode item = itemAt(root, input, Integer.parseInt(message.group(1)));
        String role = item.path("role").asText();
        if (ApiTypeShapes.CHAT_COMPLETIONS.equals(shape)) {
            return Set.of("user", "assistant", "tool").contains(role) && message.group(2).isEmpty();
        }
        if (!ApiTypeShapes.ANTHROPIC_MESSAGES.equals(shape) || !Set.of("user", "assistant").contains(role)) {
            return false;
        }
        Matcher block = Pattern.compile("\\[(\\d+)]\\.(text|content)").matcher(message.group(2));
        if (!block.matches()) {
            return false;
        }
        String blockType = item.path("content").path(Integer.parseInt(block.group(1))).path("type").asText();
        return block.group(2).equals("text") && blockType.equals("text")
                || block.group(2).equals("content") && blockType.equals("tool_result");
    }
}
