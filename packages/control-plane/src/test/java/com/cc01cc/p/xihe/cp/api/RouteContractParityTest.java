package com.cc01cc.p.xihe.cp.api;

import com.cc01cc.p.xihe.cp.AbstractReusableIntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.mvc.method.RequestMappingInfo;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;
import org.yaml.snakeyaml.Yaml;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.SortedSet;
import java.util.TreeSet;
import static org.junit.jupiter.api.Assertions.assertEquals;

class RouteContractParityTest extends AbstractReusableIntegrationTest {
    @Autowired
    @Qualifier("requestMappingHandlerMapping")
    private RequestMappingHandlerMapping handlerMapping;
    private static final String RUNTIME_SERVICE = "runtime-service";   // served by packages/runtime (Rust)
    private static final String AGENT_SERVICE = "agent-service";       // served by packages/agent (Python)
    private static final String SPRINGDOC = "springdoc";              // springdoc framework endpoints
    private static final String BOOT_ERROR = "spring-boot-error";     // BasicErrorController
    private static final String KEPT_BY_DESIGN = "kept-by-design";     // contract convenience spelling, intentionally kept
    private static final Map<String, String> EXEMPT_IMPLEMENTED = new LinkedHashMap<>();
    private static final Map<String, String> EXEMPT_DOCUMENTED = new LinkedHashMap<>();
    private static final Map<String, String> KNOWN_GAPS = new LinkedHashMap<>();
    private static final Map<String, String> PLANNED_APIS = new LinkedHashMap<>();
    private static final Map<String, String> PARAM_NAME_EXEMPT = new LinkedHashMap<>();
    static {
        EXEMPT_IMPLEMENTED.put("/error", BOOT_ERROR);
        EXEMPT_IMPLEMENTED.put("/swagger-ui.html", SPRINGDOC);
        EXEMPT_IMPLEMENTED.put("/v3/api-docs", SPRINGDOC);
        EXEMPT_IMPLEMENTED.put("/v3/api-docs.yaml", SPRINGDOC);
        EXEMPT_IMPLEMENTED.put("/v3/api-docs/swagger-config", SPRINGDOC);
        EXEMPT_DOCUMENTED.put("/internal/v1/runtime/capabilities/direct-attach/probe", RUNTIME_SERVICE);
        EXEMPT_DOCUMENTED.put("/internal/v1/runtime/remote-mcp/{}/{}/call", RUNTIME_SERVICE);
        EXEMPT_DOCUMENTED.put("/internal/v1/runtime/workspaces", RUNTIME_SERVICE);
        EXEMPT_DOCUMENTED.put("/internal/v1/runtime/workspaces/delete", RUNTIME_SERVICE);
        EXEMPT_DOCUMENTED.put("/internal/v1/runtime/workspaces/{}/checkpoints/blob", RUNTIME_SERVICE);
        EXEMPT_DOCUMENTED.put("/internal/v1/runtime/workspaces/{}/checkpoints/capture", RUNTIME_SERVICE);
        EXEMPT_DOCUMENTED.put("/internal/v1/runtime/workspaces/{}/checkpoints/cleanup", RUNTIME_SERVICE);
        EXEMPT_DOCUMENTED.put("/internal/v1/runtime/workspaces/{}/checkpoints/gc", RUNTIME_SERVICE);
        EXEMPT_DOCUMENTED.put("/internal/v1/runtime/workspaces/{}/checkpoints/revert", RUNTIME_SERVICE);
        EXEMPT_DOCUMENTED.put("/internal/v1/runtime/workspaces/{}/checkpoints/revert/preview", RUNTIME_SERVICE);
        EXEMPT_DOCUMENTED.put("/internal/v1/runtime/workspaces/{}/executions/{}/cancel", RUNTIME_SERVICE);
        EXEMPT_DOCUMENTED.put("/internal/v1/runtime/workspaces/{}/files/delete", RUNTIME_SERVICE);
        EXEMPT_DOCUMENTED.put("/internal/v1/runtime/workspaces/{}/files/list", RUNTIME_SERVICE);
        EXEMPT_DOCUMENTED.put("/internal/v1/runtime/workspaces/{}/files/mkdir", RUNTIME_SERVICE);
        EXEMPT_DOCUMENTED.put("/internal/v1/runtime/workspaces/{}/files/read", RUNTIME_SERVICE);
        EXEMPT_DOCUMENTED.put("/internal/v1/runtime/workspaces/{}/files/stat", RUNTIME_SERVICE);
        EXEMPT_DOCUMENTED.put("/internal/v1/runtime/workspaces/{}/files/write/{}", RUNTIME_SERVICE);
        EXEMPT_DOCUMENTED.put("/internal/v1/runtime/workspaces/{}/git-diff", RUNTIME_SERVICE);
        EXEMPT_DOCUMENTED.put("/internal/v1/runtime/workspaces/{}/git-facts", RUNTIME_SERVICE);
        EXEMPT_DOCUMENTED.put("/internal/v1/runtime/workspaces/{}/git-log", RUNTIME_SERVICE);
        EXEMPT_DOCUMENTED.put("/internal/v1/runtime/workspaces/{}/git-status", RUNTIME_SERVICE);
        EXEMPT_DOCUMENTED.put("/internal/v1/runtime/workspaces/{}/jobs/cancel", RUNTIME_SERVICE);
        EXEMPT_DOCUMENTED.put("/internal/v1/runtime/workspaces/{}/jobs/capabilities", RUNTIME_SERVICE);
        EXEMPT_DOCUMENTED.put("/internal/v1/runtime/workspaces/{}/jobs/cleanup", RUNTIME_SERVICE);
        EXEMPT_DOCUMENTED.put("/internal/v1/runtime/workspaces/{}/jobs/output", RUNTIME_SERVICE);
        EXEMPT_DOCUMENTED.put("/internal/v1/runtime/workspaces/{}/jobs/start", RUNTIME_SERVICE);
        EXEMPT_DOCUMENTED.put("/internal/v1/runtime/workspaces/{}/jobs/status", RUNTIME_SERVICE);
        EXEMPT_DOCUMENTED.put("/internal/v1/runtime/workspaces/{}/materialize", RUNTIME_SERVICE);
        EXEMPT_DOCUMENTED.put("/internal/v1/runtime/workspaces/{}/mcp", RUNTIME_SERVICE);
        EXEMPT_DOCUMENTED.put("/internal/v1/runtime/workspaces/{}/mcp/servers", RUNTIME_SERVICE);
        EXEMPT_DOCUMENTED.put("/internal/v1/runtime/workspaces/{}/mcp/servers/{}", RUNTIME_SERVICE);
        EXEMPT_DOCUMENTED.put("/internal/v1/runtime/workspaces/{}/mcp/stdio/{}", RUNTIME_SERVICE);
        EXEMPT_DOCUMENTED.put("/internal/v1/runtime/workspaces/{}/release", RUNTIME_SERVICE);
        EXEMPT_DOCUMENTED.put("/internal/v1/runtime/workspaces/{}/status", RUNTIME_SERVICE);
        EXEMPT_DOCUMENTED.put("/internal/v1/agent/approval/pending", AGENT_SERVICE);
        EXEMPT_DOCUMENTED.put("/internal/v1/agent/approval/respond", AGENT_SERVICE);
        EXEMPT_DOCUMENTED.put("/internal/v1/agent/approval/{}", AGENT_SERVICE);
        EXEMPT_DOCUMENTED.put("/internal/v1/agent/chat", AGENT_SERVICE);
        EXEMPT_DOCUMENTED.put("/internal/v1/agent/health", AGENT_SERVICE);
        EXEMPT_DOCUMENTED.put("/internal/v1/agent/judge/decide", AGENT_SERVICE);
        EXEMPT_DOCUMENTED.put("/internal/v1/agent/mcp/reinit", AGENT_SERVICE);
        EXEMPT_DOCUMENTED.put("/internal/v1/agent/registry/workers", AGENT_SERVICE);
        EXEMPT_DOCUMENTED.put("/internal/v1/agent/registry/workers/{}/disable", AGENT_SERVICE);
        EXEMPT_DOCUMENTED.put("/internal/v1/agent/registry/workers/{}/enable", AGENT_SERVICE);
        EXEMPT_DOCUMENTED.put("/internal/v1/agent/runs/{}/cancel", AGENT_SERVICE);
        EXEMPT_DOCUMENTED.put("/internal/v1/agent/summarize", AGENT_SERVICE);
        EXEMPT_DOCUMENTED.put("/internal/v1/agent/tools", AGENT_SERVICE);
        EXEMPT_DOCUMENTED.put("/internal/v1/agent/user-question/respond", AGENT_SERVICE);
        EXEMPT_DOCUMENTED.put("/api/v1/config/model-config", KEPT_BY_DESIGN);
        EXEMPT_DOCUMENTED.put("/api/v1/config/{}/model-config", KEPT_BY_DESIGN);
    }
    @Test
    void implementedRoutesAndDocumentedPathsMatchInBothDirections() throws Exception {
        Map<String, String> implemented = mapToSample(implementedRoutes());
        Map<String, String> documented = mapToSample(documentedRoutes());
        List<String> missing = difference(implemented.keySet(), documented.keySet());
        List<String> extra = difference(documented.keySet(), implemented.keySet());
        List<String> unexpectedMissing = notExempt(missing, EXEMPT_IMPLEMENTED, KNOWN_GAPS);
        List<String> unexpectedExtra = notExempt(extra, EXEMPT_DOCUMENTED, KNOWN_GAPS, PLANNED_APIS);
        int[] missingBuckets = classify(missing, EXEMPT_IMPLEMENTED, KNOWN_GAPS);
        int[] extraBuckets = classify(extra, EXEMPT_DOCUMENTED, KNOWN_GAPS, PLANNED_APIS);
        System.out.println("[bl320] implemented=" + implemented.size() + " documented=" + documented.size()
                + " | missing: total=" + missing.size() + " framework=" + missingBuckets[0]
                + " frozen-gap=" + missingBuckets[1] + " unexpected=" + unexpectedMissing.size()
                + " | extra: total=" + extra.size() + " cross-service/kept-by-design=" + extraBuckets[0]
                + " frozen-gap=" + extraBuckets[1] + " planned=" + extraBuckets[2]
                + " unexpected=" + unexpectedExtra.size()
                + " | param-name-exempt=" + PARAM_NAME_EXEMPT.size());
        assertBucketsAccountForTotal("missing", missing.size(), missingBuckets, unexpectedMissing.size());
        assertBucketsAccountForTotal("extra", extra.size(), extraBuckets, unexpectedExtra.size());
        assertEquals(List.of(), unexpectedMissing, () -> report(
                "route(s) implemented but missing from spec/protocol/http/openapi.yaml", unexpectedMissing, missing,
                implemented, EXEMPT_IMPLEMENTED, KNOWN_GAPS));
        assertEquals(List.of(), unexpectedExtra, () -> report(
                "route(s) documented in spec/protocol/http/openapi.yaml but implemented by no CP controller",
                unexpectedExtra, extra, documented, EXEMPT_DOCUMENTED, KNOWN_GAPS));
        Set<String> gapHits = new TreeSet<>(intersectShapes(missing, KNOWN_GAPS.keySet()));
        gapHits.addAll(intersectShapes(extra, KNOWN_GAPS.keySet()));
        assertEquals(new TreeSet<>(KNOWN_GAPS.keySet()), gapHits,
                "KNOWN_GAPS drifted — fixed gaps must be removed from the list, new ones must be bucketed "
                        + "explicitly (see workspace one:.local/evidence/bl-320-route-contract-parity.md)");
        Set<String> plannedHits = new TreeSet<>(intersectShapes(extra, PLANNED_APIS.keySet()));
        SortedSet<String> rottenPlanned = new TreeSet<>(difference(PLANNED_APIS.keySet(), plannedHits));
        assertEquals(new TreeSet<>(PLANNED_APIS.keySet()), plannedHits,
                () -> "PLANNED_APIS drifted — delete the landed entries from the list, re-key a moved "
                        + "one (D-932): " + rottenPlanned
                        + " (see workspace one:/internal/A03-xihe/evidence/2026-11-12-planned-apis-self-clean/)");
        assertVariableNamesMatch(documentedRoutes(), implementedRoutes());
    }
    @Test
    void mcpStatelessEndpointsDocument405StatusCodes() throws Exception {
        Path contract = Path.of("..", "..", "spec", "protocol", "http", "openapi.yaml");
        try (InputStream input = Files.newInputStream(contract)) {
            Map<?, ?> document = new Yaml().load(input);
            Map<?, ?> paths = (Map<?, ?>) document.get("paths");
            Map<?, ?> mcpPath = (Map<?, ?>) paths.get("/api/v1/mcp");
            org.junit.jupiter.api.Assertions.assertNotNull(mcpPath, "/api/v1/mcp must be documented");
            for (String verb : List.of("get", "delete")) {
                Map<?, ?> op = (Map<?, ?>) mcpPath.get(verb);
                org.junit.jupiter.api.Assertions.assertNotNull(op, verb + " /api/v1/mcp must exist");
                Map<?, ?> responses = (Map<?, ?>) op.get("responses");
                org.junit.jupiter.api.Assertions.assertTrue(
                        responses.containsKey("405") || responses.containsKey(405),
                        verb + " /api/v1/mcp must document 405");
                org.junit.jupiter.api.Assertions.assertFalse(
                        responses.containsKey("200") || responses.containsKey(200)
                                || responses.containsKey("204") || responses.containsKey(204),
                        verb + " /api/v1/mcp must not document 200/204");
            }
        }
    }
    private void assertVariableNamesMatch(List<String> documentedRaw, List<String> implementedRaw) {
        Map<String, List<String>> documentedByName = variablesByName(documentedRaw);
        Map<String, List<String>> implementedByName = variablesByName(implementedRaw);
        List<String> mismatches = new ArrayList<>();
        for (Map.Entry<String, List<String>> entry : documentedByName.entrySet()) {
            List<String> implementedVariables = implementedByName.get(entry.getKey());
            if (implementedVariables == null || PARAM_NAME_EXEMPT.containsKey(entry.getKey())) {
                continue;
            }
            if (!entry.getValue().equals(implementedVariables)) {
                mismatches.add(entry.getKey() + " documented=" + entry.getValue()
                        + " implemented=" + implementedVariables);
            }
        }
        assertEquals(List.of(), mismatches,
                () -> "path-variable names differ between the contract and the controllers (runtime-equal, "
                        + "but client codegen sees them); fix the contract or add an explicit "
                        + "PARAM_NAME_EXEMPT entry with a reason:\n  " + String.join("\n  ", mismatches));
    }
    private static Map<String, List<String>> variablesByName(List<String> rawRoutes) {
        Map<String, List<String>> byName = new LinkedHashMap<>();
        for (String raw : rawRoutes) {
            Parsed parsed = parse(pathOf(raw));
            byName.put(parsed.shape(), parsed.variables());
        }
        return byName;
    }
    private static final Set<String> OPENAPI_OPERATIONS =
            Set.of("get", "post", "put", "delete", "options", "head", "patch", "trace");
    private List<String> implementedRoutes() {
        List<String> routes = new ArrayList<>();
        for (Map.Entry<RequestMappingInfo, HandlerMethod> entry : handlerMapping.getHandlerMethods().entrySet()) {
            RequestMappingInfo info = entry.getKey();
            Set<RequestMethod> methods = info.getMethodsCondition().getMethods();
            for (String pattern : info.getPatternValues()) {
                if (methods.isEmpty()) {
                    routes.add("ANY " + pattern);
                } else {
                    for (RequestMethod method : methods) {
                        routes.add(method.name() + " " + pattern);
                    }
                }
            }
        }
        return routes;
    }
    private List<String> documentedRoutes() throws Exception {
        Path contract = Path.of("..", "..", "spec", "protocol", "http", "openapi.yaml");
        List<String> routes = new ArrayList<>();
        try (InputStream input = Files.newInputStream(contract)) {
            Map<?, ?> document = new Yaml().load(input);
            Map<?, ?> paths = (Map<?, ?>) document.get("paths");
            for (Map.Entry<?, ?> item : paths.entrySet()) {
                Map<?, ?> operations = (Map<?, ?>) item.getValue();
                for (Map.Entry<?, ?> operation : operations.entrySet()) {
                    String verb = String.valueOf(operation.getKey()).toLowerCase(Locale.ROOT);
                    if (OPENAPI_OPERATIONS.contains(verb)) {
                        routes.add(verb.toUpperCase(Locale.ROOT) + " " + item.getKey());
                    }
                }
            }
        }
        return routes;
    }
    private static Map<String, String> mapToSample(List<String> rawRoutes) {
        Map<String, String> byKey = new LinkedHashMap<>();
        for (String raw : rawRoutes) {
            byKey.putIfAbsent(methodOf(raw) + " " + parse(pathOf(raw)).shape(), raw.trim());
        }
        return byKey;
    }
    private static String methodOf(String rawRoute) {
        int space = rawRoute.indexOf(' ');
        return space < 0 ? "ANY" : rawRoute.substring(0, space).trim().toUpperCase(Locale.ROOT);
    }
    private static String pathOf(String rawRoute) {
        int space = rawRoute.indexOf(' ');
        return space < 0 ? rawRoute : rawRoute.substring(space + 1);
    }
    private static List<String> difference(java.util.Set<String> left, java.util.Set<String> right) {
        SortedSet<String> diff = new TreeSet<>(left);
        diff.removeAll(right);
        return new ArrayList<>(diff);
    }
    private static List<String> notExempt(List<String> candidates, Map<String, String>... exempt) {
        List<String> residual = new ArrayList<>();
        for (String candidate : candidates) {
            String shape = parse(pathOf(candidate)).shape();
            boolean allowed = false;
            for (Map<String, String> bucket : exempt) {
                if (bucket.containsKey(shape)) {
                    allowed = true;
                    break;
                }
            }
            if (!allowed) {
                residual.add(candidate);
            }
        }
        return residual;
    }
    private static List<String> intersectShapes(List<String> candidates, java.util.Set<String> allowedShapes) {
        SortedSet<String> hits = new TreeSet<>();
        for (String candidate : candidates) {
            String shape = parse(pathOf(candidate)).shape();
            if (allowedShapes.contains(shape)) {
                hits.add(shape);
            }
        }
        return new ArrayList<>(hits);
    }
    private static int[] classify(List<String> candidates, Map<String, String>... buckets) {
        int[] counts = new int[buckets.length];
        for (String candidate : candidates) {
            String shape = parse(pathOf(candidate)).shape();
            for (int i = 0; i < buckets.length; i++) {
                if (buckets[i].containsKey(shape)) {
                    counts[i]++;
                    break;
                }
            }
        }
        return counts;
    }
    private static void assertBucketsAccountForTotal(String axis, int total, int[] bucketCounts,
            int unexpected) {
        int sum = java.util.Arrays.stream(bucketCounts).sum();
        assertEquals(total, sum + unexpected,
                () -> axis + " bucketing does not add up: total=" + total + " buckets="
                        + java.util.Arrays.toString(bucketCounts) + " unexpected=" + unexpected);
    }
    private static int countIn(List<String> candidates, Map<String, String> bucket) {
        return intersectShapes(candidates, bucket.keySet()).size();
    }
    private static String report(String headline, List<String> unexpected, List<String> allKeys,
            Map<String, String> samples, Map<String, String> exemptA, Map<String, String> exemptB) {
        StringBuilder message = new StringBuilder(headline).append('=').append(unexpected.size()).append('\n');
        for (String key : unexpected) {
            message.append("  - ").append(key).append("   (sample: ").append(samples.get(key)).append(")\n");
        }
        message.append("  full diff (").append(allKeys.size()).append("):\n");
        for (String key : allKeys) {
            String shape = parse(pathOf(key)).shape();
            String reason = exemptA.getOrDefault(shape, exemptB.getOrDefault(shape, "UNEXPLAINED"));
            message.append("    ").append(key).append("  [").append(reason).append("]\n");
        }
        return message.toString();
    }
    private static Parsed parse(String raw) {
        String path = raw.trim();
        StringBuilder shape = new StringBuilder();
        List<String> variables = new ArrayList<>();
        StringBuilder current = null;
        int depth = 0;
        for (int index = 0; index < path.length(); index++) {
            char character = path.charAt(index);
            if (character == '{') {
                depth++;
                if (depth == 1) {
                    current = new StringBuilder();
                } else {
                    current.append(character);
                }
                continue;
            }
            if (character == '}' && depth > 0) {
                depth--;
                if (depth == 0) {
                    String inner = current.toString();
                    int colon = inner.indexOf(':');
                    variables.add(colon >= 0 ? inner.substring(0, colon).trim() : inner.trim());
                    shape.append("{}");
                    current = null;
                } else {
                    current.append(character);
                }
                continue;
            }
            if (depth > 0) {
                current.append(character);
            } else {
                shape.append(character);
            }
        }
        return new Parsed(canonicalize(shape.toString()), List.copyOf(variables));
    }
    private static String canonicalize(String path) {
        String value = path;
        while (value.contains("//")) {
            value = value.replace("//", "/");
        }
        if (value.length() > 1 && value.endsWith("/")) {
            value = value.substring(0, value.length() - 1);
        }
        return value;
    }
    private record Parsed(String shape, List<String> variables) {
    }
}
