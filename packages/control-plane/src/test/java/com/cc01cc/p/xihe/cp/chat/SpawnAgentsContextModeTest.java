package com.cc01cc.p.xihe.cp.chat;

import tools.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * task-1880: the durable spawn argument parser is the single owner of
 * {@code targetSessionId}/{@code contextMode}/{@code contextRefs}/{@code snapshotId}.
 *
 * <p>These are branch-level assertions over the canonical body; the reuse transaction itself is
 * covered by the PostgreSQL spawn lane. A malformed value must be rejected, never dropped, because
 * the canonical body is what an approval grant hashes.</p>
 */
class SpawnAgentsContextModeTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    private SpawnAgents.SpawnArguments parse(String json) {
        return SpawnAgents.deriveSpawnArguments(json, objectMapper,
                LoggerFactory.getLogger(SpawnAgentsContextModeTest.class));
    }

    @Test
    void promptOnlyCallKeepsTheHistoricalFreshMode() {
        SpawnAgents.SpawnArguments arguments = parse("{\"prompt\":\"child task\"}");

        assertEquals(SpawnAgents.CONTEXT_MODE_FRESH, arguments.contextMode());
        assertEquals(null, arguments.targetSessionId());
        assertEquals(List.of(), arguments.contextRefs());
        assertTrue(SpawnAgents.authorizationBody(arguments, objectMapper)
                .contains("\"contextMode\":\"fresh\""));
    }

    @Test
    void targetSessionDefaultsToContinueAndRoundTripsInTheCanonicalBody() {
        String target = "11111111-1111-1111-1111-111111111111";
        SpawnAgents.SpawnArguments arguments = parse(
                "{\"prompt\":\"continue it\",\"targetSessionId\":\"" + target + "\"}");

        assertEquals(target, arguments.targetSessionId());
        assertEquals(SpawnAgents.CONTEXT_MODE_CONTINUE, arguments.contextMode());
        String body = SpawnAgents.authorizationBody(arguments, objectMapper);
        assertTrue(body.contains("\"targetSessionId\":\"" + target + "\""));
        assertTrue(body.contains("\"contextMode\":\"continue\""));
    }

    @Test
    void continueWithoutATargetIsRejectedInsteadOfSilentlyBecomingFresh() {
        assertInvalid("{\"prompt\":\"x\",\"contextMode\":\"continue\"}");
    }

    @Test
    void unknownModeIsRejected() {
        assertInvalid("{\"prompt\":\"x\",\"contextMode\":\"replay\"}");
    }

    @Test
    void unknownArgumentKeyIsRejected() {
        assertInvalid("{\"prompt\":\"x\",\"targetSessionID\":\"typo\"}");
    }

    @Test
    void refsModeRequiresANonEmptyTextualArray() {
        SpawnAgents.SpawnArguments arguments = parse(
                "{\"prompt\":\"x\",\"contextMode\":\"refs\",\"contextRefs\":[\"task:1\",\"decision:2\"]}");

        assertEquals(SpawnAgents.CONTEXT_MODE_REFS, arguments.contextMode());
        assertEquals(List.of("task:1", "decision:2"), arguments.contextRefs());
        String body = SpawnAgents.authorizationBody(arguments, objectMapper);
        assertTrue(body.contains("\"contextRefs\":[\"task:1\",\"decision:2\"]"));

        assertInvalid("{\"prompt\":\"x\",\"contextMode\":\"refs\"}");
        assertInvalid("{\"prompt\":\"x\",\"contextMode\":\"refs\",\"contextRefs\":[]}");
        assertInvalid("{\"prompt\":\"x\",\"contextMode\":\"fresh\",\"contextRefs\":[\"task:1\"]}");
        assertInvalid("{\"prompt\":\"x\",\"contextMode\":\"refs\",\"contextRefs\":[1]}");
    }

    @Test
    void snapshotModeRequiresAnIdAndFreshModeRejectsOne() {
        SpawnAgents.SpawnArguments arguments = parse(
                "{\"prompt\":\"x\",\"contextMode\":\"snapshot\",\"snapshotId\":\"snap-2026-12-04\"}");

        assertEquals("snap-2026-12-04", arguments.snapshotId());
        assertTrue(SpawnAgents.authorizationBody(arguments, objectMapper)
                .contains("\"snapshotId\":\"snap-2026-12-04\""));

        assertInvalid("{\"prompt\":\"x\",\"contextMode\":\"snapshot\"}");
        assertInvalid("{\"prompt\":\"x\",\"contextMode\":\"fresh\",\"snapshotId\":\"snap-1\"}");
    }

    @Test
    void modesThatAlwaysCreateANewChildRejectATarget() {
        String target = UUID.randomUUID().toString();
        assertInvalid("{\"prompt\":\"x\",\"contextMode\":\"fresh\",\"targetSessionId\":\""
                + target + "\"}");
        assertInvalid("{\"prompt\":\"x\",\"contextMode\":\"refs\",\"targetSessionId\":\""
                + target + "\",\"contextRefs\":[\"task:" + UUID.randomUUID() + "\"]}");
        assertInvalid("{\"prompt\":\"x\",\"contextMode\":\"snapshot\",\"targetSessionId\":\""
                + target + "\",\"snapshotId\":\"snap-1\"}");
    }

    @Test
    void forkMayForkAnExplicitTargetChild() {
        String target = UUID.randomUUID().toString();
        SpawnAgents.SpawnArguments arguments = parse(
                "{\"prompt\":\"x\",\"contextMode\":\"fork\",\"targetSessionId\":\""
                        + target + "\"}");

        assertEquals(SpawnAgents.CONTEXT_MODE_FORK, arguments.contextMode());
        assertEquals(target, arguments.targetSessionId());
        assertTrue(SpawnAgents.isExecutableContextMode(arguments.contextMode()));
    }

    @Test
    void forkAndRefsAreExecutableButSnapshotStaysClosed() {
        assertTrue(SpawnAgents.isExecutableContextMode(SpawnAgents.CONTEXT_MODE_FRESH));
        assertTrue(SpawnAgents.isExecutableContextMode(SpawnAgents.CONTEXT_MODE_CONTINUE));
        assertTrue(SpawnAgents.isExecutableContextMode(SpawnAgents.CONTEXT_MODE_FORK));
        assertTrue(SpawnAgents.isExecutableContextMode(SpawnAgents.CONTEXT_MODE_REFS));
        assertEquals(false, SpawnAgents.isExecutableContextMode(SpawnAgents.CONTEXT_MODE_SNAPSHOT));
        com.cc01cc.p.xihe.cp.config.CpApiException refused = SpawnAgents
                .contextModeUnsupported(SpawnAgents.CONTEXT_MODE_SNAPSHOT);
        assertEquals("SPAWN_CONTEXT_MODE_UNSUPPORTED", refused.getCode());
    }

    @Test
    void refsAreTypedUuidReferencesNotFreeText() {
        String id = UUID.randomUUID().toString();
        assertEquals(List.of(new com.cc01cc.p.xihe.cp.collab.RefVisibility.RefKey("task", id)),
                SpawnContextSeeder.parseRefs(List.of("task:" + id)));

        assertThrows(com.cc01cc.p.xihe.cp.config.CpApiException.class,
                () -> SpawnContextSeeder.parseRefs(List.of("task:1")));
        assertThrows(com.cc01cc.p.xihe.cp.config.CpApiException.class,
                () -> SpawnContextSeeder.parseRefs(List.of("unknown:" + id)));
    }

    private void assertInvalid(String json) {
        com.cc01cc.p.xihe.cp.config.CpApiException refused = assertThrows(
                com.cc01cc.p.xihe.cp.config.CpApiException.class, () -> parse(json));
        assertEquals("SPAWN_ARGUMENTS_INVALID", refused.getCode());
    }
}
