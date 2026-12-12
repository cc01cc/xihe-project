package com.cc01cc.p.xihe.cp.principal.service;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AgentMemoryTokenEstimateContractTest {
    private static final Path FIXTURE = Path.of("..", "..", "spec", "fixtures",
            "memory-token-estimate.json");
    @Test
    void cpAndAgentUseTheSameEstimateRule() throws IOException {
        assertTrue(Files.isRegularFile(FIXTURE), "shared fixture is missing: " + FIXTURE.toAbsolutePath());
        JsonNode root = new ObjectMapper().readTree(Files.readString(FIXTURE));
        JsonNode cases = root.path("cases");
        assertNotNull(cases, "fixture must carry a cases array");
        assertTrue(cases.isArray() && !cases.isEmpty(), "fixture needs at least one case");
        for (JsonNode item : cases) {
            String input = item.path("input").asText();
            int expected = item.path("tokens").asInt();
            assertTrue(expected == AgentMemoryInjectionService.estimateTokens(input),
                    "estimate drift for input of length " + input.length() + ": CP says "
                            + AgentMemoryInjectionService.estimateTokens(input) + ", contract says "
                            + expected);
        }
    }
}
