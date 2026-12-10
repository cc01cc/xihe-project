package com.cc01cc.p.xihe.cp.chat;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * task-2279: CP must emit exactly the task-2274 childResults fixture.
 *
 * <p>The fixture is the cross-lane contract. The CP test resource is a copy; the last test
 * compares it byte-for-byte with the Agent-owned file so a one-sided edit fails loudly instead
 * of becoming a silent wire drift.</p>
 */
class SpawnJoinContractTest {

    private static final Path AGENT_FIXTURE =
            Path.of("..", "agent", "tests", "fixtures", "wave3-spawn-join-contract.json");
    private static final Set<String> WIRE_KEYS = Set.of(
            "toolCallId", "childSessionId", "childRunId", "state",
            "summary", "errorCode", "truncated");

    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void cpResourceMatchesTheAgentOwnedFixtureByteForByte() throws Exception {
        if (!Files.isRegularFile(AGENT_FIXTURE)) {
            fail("Agent fixture is missing at " + AGENT_FIXTURE.toAbsolutePath()
                    + "; the shared contract cannot be verified");
        }
        byte[] agent = Files.readAllBytes(AGENT_FIXTURE);
        byte[] cp;
        try (InputStream in = getClass().getResourceAsStream("/spawn-join/wave3-spawn-join-contract.json")) {
            cp = in == null ? null : in.readAllBytes();
        }
        assertTrue(cp != null, "CP test resource is missing");
        assertEquals(new String(agent, java.nio.charset.StandardCharsets.UTF_8),
                new String(cp, java.nio.charset.StandardCharsets.UTF_8),
                "CP and Agent must share the same childResults fixture");
    }

    @Test
    void fixtureRoundTripsThroughTheProducersWireShape() throws Exception {
        JsonNode root = fixture();
        List<SpawnJoinChildResult> results = parse(root.path("continuationChildResults"));
        assertEquals(2, results.size());
        for (int i = 0; i < results.size(); i++) {
            assertEquals(WIRE_KEYS, results.get(i).toWire().keySet());
            assertEquals(root.path("continuationChildResults").get(i), mapper.valueToTree(results.get(i).toWire()));
        }
        assertNull(results.getFirst().errorCode());
        assertEquals("RUN_BUDGET_EXHAUSTED", results.get(1).errorCode());
        assertTrue(results.get(1).truncated());
    }

    @Test
    void summaryIsRedactedAndLimitedByCodePointsWithoutBreakingSurrogates() {
        SpawnJoinChildResult.Summary shortSummary = SpawnJoinChildResult.summarize("Bearer abc.def ghi");
        assertTrue(shortSummary.text().contains("***redacted***"), shortSummary.text());
        assertFalse(shortSummary.truncated());

        SpawnJoinChildResult.Summary exact = SpawnJoinChildResult.summarize("a".repeat(4000));
        assertFalse(exact.truncated());
        assertEquals(4000, exact.text().codePointCount(0, exact.text().length()));

        SpawnJoinChildResult.Summary over = SpawnJoinChildResult.summarize("a".repeat(4001));
        assertTrue(over.truncated());
        assertEquals(4000, over.text().codePointCount(0, over.text().length()));

        SpawnJoinChildResult.Summary emoji = SpawnJoinChildResult.summarize("😀".repeat(4001));
        assertTrue(emoji.truncated());
        assertEquals(4000, emoji.text().codePointCount(0, emoji.text().length()));
        assertFalse(hasUnpairedSurrogate(emoji.text()),
                "a truncated surrogate pair must not leak a lone surrogate");
    }

    @Test
    void missingFieldsUnknownToolCallAndDuplicateRunsFailClosed() throws Exception {
        SpawnJoinChildResult first = result("aaaaaaaa-1111-4111-8111-111111111111",
                "bbbbbbbb-2222-4222-8222-222222222222", "cccccccc-3333-4333-8333-333333333333");

        assertThrows(SpawnJoinChildResult.SpawnJoinValidationException.class,
                () -> new SpawnJoinChildResult(null, first.childSessionId(), first.childRunId(),
                        "succeeded", "", null, false));
        assertThrows(SpawnJoinChildResult.SpawnJoinValidationException.class,
                () -> new SpawnJoinChildResult(first.toolCallId(), first.childSessionId(),
                        first.childRunId(), "still_running", "", null, false));
        assertThrows(SpawnJoinChildResult.SpawnJoinValidationException.class,
                () -> new SpawnJoinChildResult(first.toolCallId(), first.childSessionId(),
                        first.childRunId(), "failed", "", "lower-case", false));
        assertThrows(SpawnJoinChildResult.SpawnJoinValidationException.class,
                () -> SpawnJoinChildResult.validateForParent(
                        List.of(first), Set.of("dddddddd-4444-4444-8444-444444444444")));
        assertThrows(SpawnJoinChildResult.SpawnJoinValidationException.class,
                () -> SpawnJoinChildResult.validateForParent(List.of(first, first), null));

        SpawnJoinChildResult second = new SpawnJoinChildResult(
                "dddddddd-4444-4444-8444-444444444444", first.childSessionId(),
                first.childRunId(), "failed", "", "RUN_TERMINAL", false);
        assertThrows(SpawnJoinChildResult.SpawnJoinValidationException.class,
                () -> SpawnJoinChildResult.validateForParent(List.of(first, second), null));
    }

    private JsonNode fixture() throws Exception {
        try (InputStream in = getClass().getResourceAsStream("/spawn-join/wave3-spawn-join-contract.json")) {
            if (in == null) {
                throw new IllegalStateException("fixture resource is missing");
            }
            return mapper.readTree(in);
        }
    }

    private List<SpawnJoinChildResult> parse(JsonNode array) {
        List<SpawnJoinChildResult> results = new ArrayList<>();
        for (JsonNode node : array) {
            results.add(new SpawnJoinChildResult(
                    node.path("toolCallId").asText(),
                    node.path("childSessionId").asText(),
                    node.path("childRunId").asText(),
                    node.path("state").asText(),
                    node.path("summary").isNull() ? null : node.path("summary").asText(),
                    node.path("errorCode").isNull() ? null : node.path("errorCode").asText(),
                    node.path("truncated").asBoolean()));
        }
        return results;
    }

    private static SpawnJoinChildResult result(String toolCall, String session, String run) {
        return new SpawnJoinChildResult(toolCall, session, run, "succeeded", "done", null, false);
    }

    private static boolean hasUnpairedSurrogate(String text) {
        for (int i = 0; i < text.length(); i++) {
            char current = text.charAt(i);
            if (Character.isHighSurrogate(current)) {
                if (i + 1 >= text.length() || !Character.isLowSurrogate(text.charAt(i + 1))) {
                    return true;
                }
                i++;
            } else if (Character.isLowSurrogate(current)) {
                return true;
            }
        }
        return false;
    }
}
