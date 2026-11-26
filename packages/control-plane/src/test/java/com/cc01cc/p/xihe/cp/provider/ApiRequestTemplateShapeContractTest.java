package com.cc01cc.p.xihe.cp.provider;

import com.cc01cc.p.xihe.cp.service.ApiRequestTemplateService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * task-1078: the declaration-vs-generator seam for API request bodies.
 *
 * <p>{@code api-input-types.json} declares {@code requestShape} for every API Type, and the Agent
 * renderer validates the body against that declaration, but nothing compared the declaration to the
 * built-in template the Control Plane actually seeds. That seam once let a chat type ship a
 * top-level {@code messages} container while its declaration (and the Agent) said
 * {@code input.messages}: the CP publish validator only ever asked CP, and CP's own validator agreed
 * with CP's own generator (task-1070 FIND-1).
 *
 * <p>This gate derives its expectation from the classpath registry (never a hard-coded type list),
 * asserts the declared conversation container is the one the generator emits, and reports how many
 * declarations it actually scanned. An empty scan is a failure, not a pass.
 */
class ApiRequestTemplateShapeContractTest {

    /** Declared top-level keys that carry structure, so their absence is a shape drift. */
    private static final Set<String> DECLARED_CONTAINER_KEYS = Set.of("messages", "input", "tools", "contents");

    private final ObjectMapper json = new ObjectMapper();
    private final ApiInputTypeService types = new ApiInputTypeService(json);
    private final ApiRequestTemplateService service = new ApiRequestTemplateService(
            null, null, null, null, json, types, null, null, null, null, null, null);

    private record Scan(int checked, List<String> violations) { }

    @Test
    void everyChatBuiltinEmitsItsDeclaredConversationContainer() throws Exception {
        Scan scan = scan(service.builtins());
        assertTrue(scan.violations().isEmpty(),
                "built-in template drifted from api-input-types.json requestShape:\n  - "
                        + String.join("\n  - ", scan.violations()));
        assertTrue(scan.checked() > 0, "scanned=0 chat built-ins: the gate found nothing to check");
        System.out.println("[shape-contract] scanned=" + scan.checked()
                + " chat built-ins across " + types.list().size() + " API Type entries");
    }

    @Test
    void responsesSeedsUseTheDeclaredInputContainerInBothRevisions() throws Exception {
        List<JsonNode> seeds = service.builtins().stream()
                .filter(node -> "openai-responses".equals(node.path("apiTypeId").asText()))
                .toList();
        assertEquals(2, seeds.size(), "openai-responses ships v1 + v2");
        for (JsonNode seed : seeds) {
            String body = seed.path("bodySource").asText();
            String label = "openai-responses v" + seed.path("version").asInt();
            assertTrue(json.readTree(body).path("input").isArray(), label + " must carry an input array");
            assertFalse(json.readTree(body).has("messages"), label + " must not carry a top-level messages key");
        }
    }

    @Test
    void legacyTopLevelMessagesShapeIsRejectedAndNamesTheType() throws Exception {
        JsonNode seed = service.builtins().stream()
                .filter(node -> "openai-responses".equals(node.path("apiTypeId").asText()))
                .filter(node -> node.path("version").asInt() == 2)
                .findFirst().orElseThrow();
        JsonNode body = json.readTree(seed.path("bodySource").asText());
        JsonNode input = body.path("input");
        assertTrue(input.isArray(), "fixture must start from the declared shape");
        ((com.fasterxml.jackson.databind.node.ObjectNode) body).remove("input");
        ((com.fasterxml.jackson.databind.node.ObjectNode) body).set("messages", input);

        JsonNode revertedSeed = seed.deepCopy();
        ((com.fasterxml.jackson.databind.node.ObjectNode) revertedSeed).put("bodySource", json.writeValueAsString(body));
        List<JsonNode> reverted = List.of(revertedSeed);
        Scan scan = scan(reverted);
        assertFalse(scan.violations().isEmpty(), "the gate must reject the pre-fix top-level messages shape");
        String joined = String.join("\n", scan.violations());
        System.out.println("[shape-contract] GATE RED (reverted template):\n" + joined);
        assertTrue(joined.contains("openai-responses"), "the violation must name the offending API Type");
        assertTrue(joined.contains("input"), "the violation must name the declared container");
    }

    @Test
    void emptyScanIsAFailureNotAPass() {
        Scan scan;
        try {
            scan = scan(List.of());
        } catch (Exception e) {
            throw new AssertionError(e);
        }
        assertEquals(0, scan.checked());
        assertThrows(AssertionError.class, () -> requireScanned(scan),
                "scanned=0 must exit red, otherwise a deleted/renamed registry reads as green");
    }

    private static void requireScanned(Scan scan) {
        if (scan.checked() == 0) {
            throw new AssertionError("scanned=0: no chat built-in templates were checked");
        }
        if (!scan.violations().isEmpty()) {
            throw new AssertionError(String.join("\n", scan.violations()));
        }
    }

    private Scan scan(List<JsonNode> builtins) throws Exception {
        int checked = 0;
        List<String> violations = new ArrayList<>();
        Map<String, String> declarations = new LinkedHashMap<>();
        for (JsonNode builtin : builtins) {
            String type = builtin.path("apiTypeId").asText();
            int version = builtin.path("apiTypeVersion").asInt();
            int revision = builtin.path("version").asInt();
            if (!"chat".equals(types.operation(type, version))) {
                continue;
            }
            checked++;
            String label = type + "@" + version + " v" + revision;
            String requestShape = String.valueOf(types.require(type, version).get("requestShape"));
            JsonNode body = json.readTree(builtin.path("bodySource").asText());
            String container = conversationContainer(requestShape);
            if (container == null) {
                violations.add(label + ": declaration has no conversation container: " + requestShape);
                continue;
            }
            declarations.put(label, container);
            JsonNode node = resolve(body, container);
            if (node == null || !node.isArray() || node.isEmpty()) {
                violations.add(label + ": declared container '" + container + "' is missing or empty; body keys="
                        + fieldNames(body));
            }
            int dot = container.lastIndexOf('.');
            if (dot > 0) {
                String leaf = container.substring(dot + 1);
                if (body.has(leaf)) {
                    violations.add(label + ": declared '" + container + "' but the conversation array is also "
                            + "emitted at top-level '" + leaf + "'");
                }
                JsonNode parent = resolve(body, container.substring(0, dot));
                if (parent == null || !parent.isObject()) {
                    violations.add(label + ": declared container parent '" + container.substring(0, dot)
                            + "' is not an object");
                }
            }
            for (String path : declaredPaths(requestShape)) {
                String top = path.split("\\.")[0];
                if (DECLARED_CONTAINER_KEYS.contains(top) && !body.has(top)) {
                    violations.add(label + ": declaration promises '" + path + "' but top-level '" + top
                            + "' is absent");
                }
            }
            if (!"${xh.model}".equals(body.path("model").asText())) {
                violations.add(label + ": model slot missing or not the read-only ${xh.model} placeholder");
            }
        }
        System.out.println("[shape-contract] scanned=" + checked + " declarations=" + declarations);
        return new Scan(checked, List.copyOf(violations));
    }

    private static List<String> declaredPaths(String requestShape) {
        List<String> paths = new ArrayList<>();
        for (String raw : requestShape.split(",")) {
            String path = raw.trim();
            if (!path.isEmpty()) {
                paths.add(path);
            }
        }
        return paths;
    }

    /** The declared path that carries the conversation/content array, e.g. {@code input.messages}. */
    private static String conversationContainer(String requestShape) {
        String inputFallback = null;
        for (String path : declaredPaths(requestShape)) {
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

    private static JsonNode resolve(JsonNode body, String path) {
        JsonNode node = body;
        for (String segment : path.split("\\.")) {
            if (node == null || !node.isObject()) {
                return null;
            }
            node = node.get(segment);
        }
        return node;
    }

    private static List<String> fieldNames(JsonNode body) {
        List<String> names = new ArrayList<>();
        body.fieldNames().forEachRemaining(names::add);
        return names;
    }
}
