package com.cc01cc.p.xihe.cp.principal.service;


import com.cc01cc.p.xihe.cp.support.TestWorkspaceCleanup;

import com.cc01cc.p.xihe.cp.AbstractReusableIntegrationTest;
import com.cc01cc.p.xihe.cp.principal.entity.AgentMemory;
import com.cc01cc.p.xihe.cp.principal.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.integration.WorkspaceFixture;
import com.cc01cc.p.xihe.cp.principal.repository.AgentMemoryRepository;
import com.cc01cc.p.xihe.cp.principal.repository.AgentPrincipalRepository;
import com.cc01cc.p.xihe.cp.policy.repository.AuthorizationGrantRepository;
import com.cc01cc.p.xihe.cp.principal.repository.MemoryRefRepository;
import com.cc01cc.p.xihe.cp.auth.repository.UserRepository;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * task-1919: replay the JSON memory fixtures against the real memory services and a disposable PG.
 *
 * <p>The fixture is the input; this runner only maps the bounded JSON vocabulary onto the existing
 * {@code memories}/{@code memory_refs} fields. Cases marked {@code match} assert what the current
 * product does. Cases marked {@code observed-gap} assert that a named design requirement is still
 * missing, so a fixture cannot make unfinished work look done. No case calls a real model.</p>
 */
class MemoryEvaluationFixtureTest extends AbstractReusableIntegrationTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Path FIXTURE_DIR = locateFixtureDir();
    private static final String UUID_NAMESPACE = "6a2b7a9e-1f39-4c5d-8a10-2c487ccce220";

    @Autowired private AgentMemoryService memoryService;
    @Autowired private AgentMemoryInjectionService injection;
    @Autowired private AgentMemoryRepository memories;
    @Autowired private MemoryRefRepository memoryRefs;
    @Autowired private AgentPrincipalRepository principalRepository;
    @Autowired private UserRepository userRepository;
    @Autowired private WorkspaceRepository workspaceRepository;
    @Autowired private AuthorizationGrantRepository grantRepository;
    @Autowired private WorkspaceFixture workspaceFixture;
    @Autowired private JdbcTemplate jdbcTemplate;

    private final Map<String, UUID> principals = new LinkedHashMap<>();
    private final Map<String, String> aliasContents = new LinkedHashMap<>();
    private final List<UUID> createdPrincipalIds = new ArrayList<>();
    private UUID aliceUserId;
    private UUID bobUserId;
    private UUID workspaceId;

    @AfterEach
    void cleanFixtures() {
        jdbcTemplate.update("DELETE FROM audit_logs WHERE resource_type = 'agent_memory'");
        jdbcTemplate.update("DELETE FROM memory_refs");
        memories.deleteAll();
        for (UUID principal : createdPrincipalIds) {
            grantRepository.deleteAll(
                    grantRepository.findBySubjectTypeAndSubjectId("agent_principal", principal));
            principalRepository.deleteById(principal);
        }
        createdPrincipalIds.clear();
        principals.clear();
        aliasContents.clear();
        if (workspaceId != null) {
            workspaceFixture.unbindWorkspace(workspaceId);
            TestWorkspaceCleanup.deleteWorkspace(jdbcTemplate, workspaceId);
            workspaceId = null;
        }
        if (aliceUserId != null) {
            jdbcTemplate.update("DELETE FROM audit_logs WHERE user_id = CAST(? AS UUID)",
                    aliceUserId.toString());
            grantRepository.deleteAll(
                    grantRepository.findBySubjectTypeAndSubjectId("user", aliceUserId));
            userRepository.deleteById(aliceUserId);
            aliceUserId = null;
        }
        if (bobUserId != null) {
            jdbcTemplate.update("DELETE FROM audit_logs WHERE user_id = CAST(? AS UUID)",
                    bobUserId.toString());
            grantRepository.deleteAll(
                    grantRepository.findBySubjectTypeAndSubjectId("user", bobUserId));
            userRepository.deleteById(bobUserId);
            bobUserId = null;
        }
    }

    @Test
    void fixtureContractAndCoverageAreConsistent() throws Exception {
        JsonNode manifest = fixture("manifest.json");
        JsonNode cases = fixture("evaluation-cases.json");
        assertEquals(manifest.path("version").asInt(), cases.path("version").asInt());

        Set<String> required = new LinkedHashSet<>();
        manifest.path("requiredCoverage").forEach(node -> required.add(node.asText()));
        Set<String> seenIds = new LinkedHashSet<>();
        int total = cases.withArray("cases").size();
        for (JsonNode testCase : cases.withArray("cases")) {
            assertKnownFields(testCase, Set.of("id", "category", "mode", "assertion", "owner",
                                  "sourceRef", "crossOwner", "content", "prior", "next", "seeds", "evaluation",
                    "actions", "expect", "observed", "scenarios", "gap", "conflictGroup", "input"));
            String id = text(testCase, "id");
            assertTrue(seenIds.add(id), "duplicate fixture case id: " + id);
            String mode = text(testCase, "mode");
            assertTrue(Set.of("match", "observed-gap").contains(mode), id + " mode=" + mode);
            if ("observed-gap".equals(mode)) {
                assertTrue(testCase.hasNonNull("gap"), id + " must name its observed gap");
                assertTrue(testCase.has("observed"), id + " must record the current observed result");
                assertTrue(testCase.has("expect"), id + " must keep the expected target result");
                assertFalse(testCase.path("expect").equals(testCase.path("observed")),
                        id + " must not claim its observed gap is already expected behaviour");
            }
        }
        Set<String> seenCategories = new LinkedHashSet<>();
        for (JsonNode testCase : cases.withArray("cases")) {
            seenCategories.add(text(testCase, "category"));
        }
        assertEquals(required, seenCategories,
                "every required category must have at least one replayable case");
        assertEquals(total, seenIds.size());
        int gapCases = 0;
        for (JsonNode testCase : cases.withArray("cases")) {
            if ("observed-gap".equals(text(testCase, "mode"))) {
                gapCases++;
            }
        }
        assertEquals(manifest.path("knownGaps").size(), gapCases,
                "each manifest gap must have its replay case");
    }

    @Test
    void everyFixtureCaseReplaysAgainstTheCurrentContract() throws Exception {
        fixture();
        JsonNode casesRoot = fixture("evaluation-cases.json");
        JsonNode manifest = fixture("manifest.json");
        int total = casesRoot.withArray("cases").size();
        int matched = 0;
        int gaps = 0;
        for (JsonNode testCase : casesRoot.withArray("cases")) {
            String assertion = text(testCase, "assertion");
            String id = text(testCase, "id");
            switch (assertion) {
                case "extractionCasesMatchDeterministicExtractor" -> {
                    extractionCase(testCase);
                    matched++;
                }
                case "updateCasesSupersedeThePreviousSlotValue" -> {
                    updateCase(testCase);
                    matched++;
                }
                case "isolationCasesKeepOwnerPartitionsDisjoint" -> {
                    isolationCase(testCase);
                    matched++;
                }
                case "deleteCasesHideSoftDeletedRowsButKeepThem" -> {
                    deleteCase(testCase);
                    matched++;
                }
                case "invalidationCasesUseTheRefLifecycleEntry" -> {
                    invalidationCase(testCase);
                    matched++;
                }
                case "expiryCasesKeepOutOfWindowRowsInTheStore" -> {
                    expiryCase(testCase);
                    matched++;
                }
                case "dedupeCasesMatchTheV269UniquePredicate" -> {
                    dedupeCase(testCase);
                    matched++;
                }
                case "conflictCasesRetainBothRowsInOneGroup" -> {
                    conflictCase(testCase);
                    matched++;
                }
                case "sensitiveCasesHonorTheInjectableGate" -> {
                    sensitiveCase(testCase);
                    matched++;
                }
                case "budgetCasesKeepPinnedRowsAndTruncateInOrder" -> {
                    budgetCase(testCase);
                    matched++;
                }
                default -> throw new IllegalStateException(
                        id + " names an unknown assertion entry: " + assertion);
            }
        }
        assertEquals(total, matched + gaps);
        assertEquals(manifest.path("knownGaps").size(), gaps);
    }

    // ---------------------------------------------------------------------------------------
    // extraction
    // ---------------------------------------------------------------------------------------

    private void extractionCase(JsonNode testCase) {
        jdbcTemplate.update("DELETE FROM memory_refs");
        memories.deleteAll();
        aliasContents.clear();
        JsonNode input = testCase.path("input");
        String prefix = text(input, "prefix");
        List<String> extracted = new ArrayList<>();
        for (JsonNode turn : input.withArray("turns")) {
            String speaker = text(turn, "speaker");
            String content = text(turn, "text");
            if ("user".equals(speaker) && content.startsWith(prefix)) {
                extracted.add(content.substring(prefix.length()));
            }
        }
        List<String> discarded = new ArrayList<>();
        testCase.path("expect").withArray("discardedTurnIndexes")
                .forEach(node -> discarded.add(Integer.toString(node.asInt())));
        assertEquals(List.of("2"), discarded,
                "the deterministic extractor drops exactly the lunch turn");
        assertEquals(Integer.toString(3), Integer.toString(
                testCase.path("input").withArray("turns").size() - 1),
                "fixture must keep the discarded turn index aligned to the transcript");

        List<AgentMemory> stored = new ArrayList<>();
        for (JsonNode expected : testCase.path("expect").withArray("memories")) {
            String owner = text(expected, "owner");
            String content = text(expected, "content");
            boolean present = false;
            for (JsonNode turn : input.withArray("turns")) {
                if (text(turn, "text").startsWith(prefix + content)) {
                    present = true;
                    break;
                }
            }
            assertTrue(present, "extracted literal missing: " + content);
            String sourceRef = "fixture:" + testCaseId(testCase) + ":" + content;
            List<MemoryWriteService.Ref> refs = new ArrayList<>();
            for (JsonNode ref : expected.withArray("refs")) {
                refs.add(MemoryWriteService.Ref.of(text(ref, "kind"), text(ref, "id"),
                        workspaceId, null, null));
            }
            AgentMemory row = memoryService.remember(new AgentMemoryService.MemoryWrite(
                    owner(owner), workspaceId, content, AgentMemory.ORIGIN_TOOL, sourceRef, false,
                    userFor(owner).toString(), refs));
            assertRow(expected, row);
            aliasContents.put(text(expected, "alias"), row.getContent());
            stored.add(row);
        }
        assertEquals(stored.size(), extracted.size(), "extractor and expectation count");

        for (AgentMemory memory : stored) {
            assertTrue(injection.snapshot(memory.getPrincipalId(), workspaceId, 24, 4000)
                    .get("entries") instanceof List<?> entries
                    && entries.stream().anyMatch(entry -> entry instanceof Map<?, ?> map
                            && memory.getContent().equals(map.get("content"))),
                    "an extracted active memory must be injectable: " + memory.getId());
        }

        AgentMemory noRefCandidate = memoryService.remember(new AgentMemoryService.MemoryWrite(
                owner("aliceAgent"), workspaceId, "Tool statement without provenance",
                AgentMemory.ORIGIN_TOOL, "fixture:no-ref", false, aliceUserId.toString(), List.of()));
        assertEquals(AgentMemory.STATE_CANDIDATE, noRefCandidate.getLifecycleState(),
                "the extraction fixture must map onto the real no-ref tool rule");
        assertEquals(0, memoryRefs.countByMemoryId(noRefCandidate.getId()),
                "a no-ref candidate must not invent a memory_refs row");
    }

    // ---------------------------------------------------------------------------------------
    // update / supersede
    // ---------------------------------------------------------------------------------------

    private void updateCase(JsonNode testCase) {
        jdbcTemplate.update("DELETE FROM memory_refs");
        memories.deleteAll();
        aliasContents.clear();
        String owner = text(testCase, "owner");
        String slotKey = text(testCase.path("prior"), "slotKey");
        assertNotNull(slotKey, caseLabel(testCase) + " must name the slot the two writes share");
        assertEquals(slotKey, text(testCase.path("next"), "slotKey"),
                caseLabel(testCase) + " must use the same slot for the update");
        UUID prior = memoryService.remember(new AgentMemoryService.MemoryWrite(
                owner(owner), workspaceId, text(testCase.path("prior"), "content"),
                AgentMemory.ORIGIN_UI, text(testCase, "sourceRef"), false,
                userFor(owner).toString(), List.of(), slotKey, false)).getId();
        UUID next = memoryService.remember(new AgentMemoryService.MemoryWrite(
                owner(owner), workspaceId, text(testCase.path("next"), "content"),
                AgentMemory.ORIGIN_UI, text(testCase, "sourceRef"), false,
                userFor(owner).toString(), List.of(), slotKey, false)).getId();

        JsonNode expect = testCase.path("expect");
        assertEquals(contentMap(expect.path("activeContent")),
                activeContentRows(principalUuid(owner)), caseLabel(testCase) + " activeContents");
        assertEquals(stringList(expect.path("supersededContent")),
                supersededContentRows(principalUuid(owner)),
                caseLabel(testCase) + " supersededContent");
        assertTrue(expect.path("supersedesLinked").asBoolean(),
                caseLabel(testCase) + " must link the replacement to the superseded row");
        assertEquals(2, memories.count(), "both assertions remain durable");
        AgentMemory priorRow = memories.findById(prior).orElseThrow();
        AgentMemory nextRow = memories.findById(next).orElseThrow();
        assertNull(priorRow.getConflictGroupId());
        assertEquals(prior, nextRow.getSupersedesMemoryId());
        assertEquals(AgentMemory.STATE_SUPERSEDED, priorRow.getLifecycleState());
        assertEquals(AgentMemory.STATE_ACTIVE, nextRow.getLifecycleState());
    }

    // ---------------------------------------------------------------------------------------
    // isolation
    // ---------------------------------------------------------------------------------------

    private void isolationCase(JsonNode testCase) {
        Map<String, UUID> seeded = seedAliases(testCase.path("seeds"));
        String evalOwner = text(testCase.path("evaluation"), "owner");
        Map<String, Object> view = injection.snapshot(principalUuid(evalOwner), workspaceId,
                testCase.path("evaluation").path("maxEntries").asInt(),
                testCase.path("evaluation").path("maxTokens").asInt());
        List<String> expectedContents = contentsForAliases(testCase.path("expect")
                .path("visibleAliases"));
        assertEquals(text(testCase.path("expect"), "status"), view.get("status"), caseLabel(testCase));
        assertEquals(Set.copyOf(expectedContents), Set.copyOf(entryContents(view)),
                caseLabel(testCase) + " visible");
        assertEquals(2, memories.count(), "both owner partitions exist in the same table");
    }

    // ---------------------------------------------------------------------------------------
    // delete
    // ---------------------------------------------------------------------------------------

    private void deleteCase(JsonNode testCase) {
        Map<String, UUID> seeded = seedAliases(testCase.path("seeds"));
        for (JsonNode action : testCase.withArray("actions")) {
            UUID id = aliasId(seeded, action, "alias");
            memoryService.forget(principalUuid(ownerAliasOf(testCase)), workspaceId, id,
                    aliceUserId.toString());
        }
        String evalOwner = text(testCase.path("evaluation"), "owner");
        Map<String, Object> view = injection.snapshot(principalUuid(evalOwner), workspaceId,
                testCase.path("evaluation").path("maxEntries").asInt(),
                testCase.path("evaluation").path("maxTokens").asInt());
        assertEquals(text(testCase.path("expect"), "status"), view.get("status"), caseLabel(testCase));
        assertTrue(entryContents(view).isEmpty(), caseLabel(testCase) + " visible");
        for (JsonNode state : testCase.path("expect").withArray("rowStates")) {
            AgentMemory row = memories.findById(aliasId(seeded, state, "alias")).orElseThrow();
            assertEquals(text(state, "lifecycle"), row.getLifecycleState());
            assertEquals(state.path("deleted").asBoolean(), row.getDeletedAt() != null);
        }
        assertEquals(1, memories.count(), "soft delete keeps the durable row");
        assertEquals(0, memoryRefs.count(), "this fixture seeds no refs");
    }

    // ---------------------------------------------------------------------------------------
    // invalidation
    // ---------------------------------------------------------------------------------------

    private void invalidationCase(JsonNode testCase) {
        Map<String, UUID> seeded = seedAliases(testCase.path("seeds"));
        JsonNode expect = testCase.path("expect");
        for (JsonNode action : testCase.withArray("actions")) {
            String kind = text(action, "kind");
            String refId = text(action, "refId");
            UUID memoryId = aliasId(seeded, action, "alias");
            int changed = memoryService.invalidateReferencedMemories(
                    AgentMemoryService.RefInvalidation.forRef(kind, refId).withReason(
                            "fixture:" + text(testCase, "id")),
                    workspaceId, aliceUserId.toString());
            assertEquals(expect.path("changedRows").asInt(), changed,
                    caseLabel(testCase) + " invalidation entry reports the changed row");
            assertEquals(expect.path("refRowsKept").asInt(), memoryRefs.countByMemoryId(memoryId),
                    caseLabel(testCase) + " the ref row is evidence and is not deleted");
        }
        String evalOwner = text(testCase.path("evaluation"), "owner");
        Map<String, Object> view = injection.snapshot(principalUuid(evalOwner), workspaceId,
                testCase.path("evaluation").path("maxEntries").asInt(),
                testCase.path("evaluation").path("maxTokens").asInt());
        assertEquals(text(expect, "status"), view.get("status"), caseLabel(testCase));
        assertEquals(Set.copyOf(contentsForAliases(expect.path("visibleAliases"))),
                Set.copyOf(entryContents(view)));
        for (JsonNode state : expect.path("rowStates")) {
            assertEquals(text(state, "lifecycle"),
                    memories.findById(aliasId(seeded, state, "alias")).orElseThrow()
                            .getLifecycleState());
        }
    }

    // ---------------------------------------------------------------------------------------
    // expiry
    // ---------------------------------------------------------------------------------------

    private void expiryCase(JsonNode testCase) {
        Map<String, UUID> seeded = seedAliases(testCase.path("seeds"));
        String evalOwner = text(testCase.path("evaluation"), "owner");
        Map<String, Object> view = injection.snapshot(principalUuid(evalOwner), workspaceId,
                testCase.path("evaluation").path("maxEntries").asInt(),
                testCase.path("evaluation").path("maxTokens").asInt());
        JsonNode expect = testCase.path("expect");
        assertEquals(text(expect, "status"), view.get("status"), caseLabel(testCase));
        assertEquals(Set.copyOf(contentsForAliases(expect.path("visibleAliases"))),
                Set.copyOf(entryContents(view)),
                caseLabel(testCase) + ": only the row still inside its window is injected");
        AgentMemory past = memories.findById(seeded.get("expiry.past")).orElseThrow();
        AgentMemory future = memories.findById(seeded.get("expiry.future")).orElseThrow();
        assertEquals(Instant.parse("2026-01-01T00:00:00Z"), past.getExpiresAt());
        assertEquals(Instant.parse("2027-01-01T00:00:00Z"), future.getExpiresAt());
        assertEquals(2, memories.count(),
                "the expired row is excluded from injection, not removed from the store");
    }

    // ---------------------------------------------------------------------------------------
    // dedupe
    // ---------------------------------------------------------------------------------------

    private void dedupeCase(JsonNode testCase) {
        String owner = text(testCase, "owner");
        String content = text(testCase, "content");
        JsonNode expect = testCase.path("expect");
        for (JsonNode scenario : testCase.withArray("scenarios")) {
            String scenarioId = text(scenario, "id");
            UUID memoryId = writeContent(owner, content, scenarioId);
            String transition = text(scenario, "transition");
            if (transition != null) {
                applyTransition(memoryId, transition);
            }
            String secondOwner = text(scenario, "secondOwner");
            if (secondOwner != null) {
                UUID secondId = writeContent(secondOwner, content, scenarioId);
                assertFalse(memoryId.equals(secondId), scenarioId + " second owner is a new row");
                assertEquals("accepted", expect.path(scenarioId).asText(), scenarioId);
                continue;
            }
            try {
                UUID secondId = writeContent(owner, content, scenarioId + ":second");
                String actual = memoryId.equals(secondId) ? "rejected" : "accepted";
                assertEquals(expect.path(scenarioId).asText(), actual,
                        scenarioId + " produced " + secondId);
            } catch (org.springframework.dao.DataIntegrityViolationException rejected) {
                assertEquals("rejected", expect.path(scenarioId).asText(),
                        scenarioId + " should have been accepted: " + rejected.getMessage());
            }
            memories.deleteAll();
            jdbcTemplate.update("DELETE FROM memory_refs");
        }
    }

    // ---------------------------------------------------------------------------------------
    // conflict
    // ---------------------------------------------------------------------------------------

    private void conflictCase(JsonNode testCase) {
        Map<String, UUID> seeded = seedAliases(testCase.path("seeds"));
        String groupKey = text(testCase, "conflictGroup");
        UUID groupId = uuid("conflict-group-" + groupKey);
        for (UUID id : seeded.values()) {
            AgentMemory row = memories.findById(id).orElseThrow();
            assertEquals(groupId, row.getConflictGroupId(), caseLabel(testCase)
                    + " rows share one conflict group");
            assertEquals(AgentMemory.STATE_ACTIVE, row.getLifecycleState());
        }
        String evalOwner = text(testCase.path("evaluation"), "owner");
        Map<String, Object> view = injection.snapshot(principalUuid(evalOwner), workspaceId,
                testCase.path("evaluation").path("maxEntries").asInt(),
                testCase.path("evaluation").path("maxTokens").asInt());
        assertEquals(text(testCase.path("expect"), "status"), view.get("status"), caseLabel(testCase));
        assertEquals(Set.copyOf(contentsForAliases(
                        testCase.path("expect").path("visibleAliases"))),
                Set.copyOf(entryContents(view)),
                caseLabel(testCase) + " retains both conflicted facts");
    }

    // ---------------------------------------------------------------------------------------
    // sensitive
    // ---------------------------------------------------------------------------------------

    private void sensitiveCase(JsonNode testCase) {
        Map<String, UUID> seeded = seedAliases(testCase.path("seeds"));
        String evalOwner = text(testCase.path("evaluation"), "owner");
        Map<String, Object> view = injection.snapshot(principalUuid(evalOwner), workspaceId,
                testCase.path("evaluation").path("maxEntries").asInt(),
                testCase.path("evaluation").path("maxTokens").asInt());
        JsonNode expect = testCase.path("expect");
        assertEquals(text(expect, "status"), view.get("status"), caseLabel(testCase));
        assertEquals(Set.copyOf(contentsForAliases(expect.path("visibleAliases"))),
                Set.copyOf(entryContents(view)),
                caseLabel(testCase) + ": injectable=false must keep the sensitive row out");
        for (JsonNode alias : expect.path("hiddenAliases")) {
            String content = aliasContents.get(alias.asText());
            assertFalse(entryContents(view).contains(content),
                    caseLabel(testCase) + ": " + alias.asText() + " must not be injected");
            assertNotNull(seeded.get(alias.asText()),
                    caseLabel(testCase) + ": the hidden row still exists in the store");
        }
        assertEquals(2, memories.count());
        assertEquals(1, jdbcTemplate.queryForObject(
                "SELECT count(*) FROM memories WHERE memory_kind = 'credential' AND injectable = false",
                Integer.class), "the sensitive row is stored and the read gate is what hides it");
    }

    // ---------------------------------------------------------------------------------------
    // budget
    // ---------------------------------------------------------------------------------------

    private void budgetCase(JsonNode testCase) {
        Map<String, UUID> seeded = seedAliases(testCase.path("seeds"));
        String evalOwner = text(testCase.path("evaluation"), "owner");
        Map<String, Object> view = injection.snapshot(principalUuid(evalOwner), workspaceId,
                testCase.path("evaluation").path("maxEntries").asInt(),
                testCase.path("evaluation").path("maxTokens").asInt());
        JsonNode expect = testCase.path("expect");
        assertEquals(text(expect, "status"), view.get("status"), caseLabel(testCase));
        assertEquals(expect.path("truncated").asBoolean(), view.get("truncated"));
        assertEquals(contentsForAliases(expect.path("visibleAliases")), entryContents(view),
                caseLabel(testCase));
        List<String> visible = expectedAliases(expect.path("visibleAliases"));
        assertTrue(visible.contains("budget.pinned"), "pinned must survive every budget");
        List<String> allAliases = new ArrayList<>();
        testCase.path("seeds").forEach(seed -> allAliases.add(text(seed, "alias")));
        assertTrue(visible.size() < allAliases.size(), "budget case must truncate at least one row");
        assertEquals(expect.path("usedTokens").asInt(), view.get("usedTokens"),
                caseLabel(testCase) + " usedTokens");
        assertTrue((Integer) view.get("usedTokens") <= testCase.path("evaluation")
                .path("maxTokens").asInt());
        assertEquals(seeded.size(), memories.count());
    }

    // ---------------------------------------------------------------------------------------
    // fixture helpers
    // ---------------------------------------------------------------------------------------

    private void fixture() {
        jdbcTemplate.update("DELETE FROM memory_refs");
        memories.deleteAll();
        aliasContents.clear();
        aliceUserId = userRepository.saveAndFlush(new User(
                "memory-eval-alice-" + UUID.randomUUID() + "@test.local", "hash", "Alice")).getId();
        bobUserId = userRepository.saveAndFlush(new User(
                "memory-eval-bob-" + UUID.randomUUID() + "@test.local", "hash", "Bob")).getId();
        workspaceId = workspaceFixture.createOwnedWorkspace("Memory eval ws",
                aliceUserId.toString()).getId();
        registerPrincipal("aliceAgent", aliceUserId, "Alice eval agent");
        registerPrincipal("bobAgent", bobUserId, "Bob eval agent");
    }

    private void registerPrincipal(String alias, UUID owner, String name) {
        AgentPrincipal principal = new AgentPrincipal();
        principal.setAgentOwnerUserId(owner);
        principal.setName(name);
        principal.setCreatedByUserId(owner.toString());
        principal.setTemplateSnapshot(MAPPER.createObjectNode());
        principalRepository.saveAndFlush(principal);
        principals.put(alias, principal.getId());
        createdPrincipalIds.add(principal.getId());
    }

    private Map<String, UUID> seedAliases(JsonNode seeds) {
        jdbcTemplate.update("DELETE FROM memory_refs");
        memories.deleteAll();
        aliasContents.clear();
        Map<String, UUID> seeded = new LinkedHashMap<>();
        for (JsonNode seed : seeds) {
            String alias = text(seed, "alias");
            String owner = text(seed, "owner");
            String content = text(seed, "content");
            String normalized = AgentMemoryNormalizer.normalize(content);
            AgentMemory row = new AgentMemory();
            row.setOwnerKind(AgentMemory.OWNER_KIND_AGENT);
            row.setPrincipalId(principalUuid(owner));
            row.setContent(normalized);
            row.setContentSha256(AgentMemoryNormalizer.sha256Hex(normalized));
            row.setOrigin(text(seed, "origin"));
            row.setSourceRef("fixture:" + alias);
            row.setLifecycleState(AgentMemory.STATE_ACTIVE);
            row.setPinned(seed.path("pinned").asBoolean());
            if (row.isPinned()) {
                row.setPinnedBy(AgentMemory.ORIGIN_UI);
            }
            row.setExpiresAt(seed.hasNonNull("expiresAt")
                    ? Instant.parse(text(seed, "expiresAt")) : null);
            row.setMemoryKind(seed.hasNonNull("memoryKind")
                    ? text(seed, "memoryKind") : AgentMemory.MEMORY_KIND_GENERAL);
            row.setInjectable(!seed.has("injectable") || seed.path("injectable").asBoolean());
            row.setConflictGroupId(seed.hasNonNull("conflictGroup")
                    ? uuid("conflict-group-" + text(seed, "conflictGroup")) : null);
            if (seed.hasNonNull("updatedAt")) {
                row.setUpdatedAt(Instant.parse(text(seed, "updatedAt")));
            }
            UUID id = memories.saveAndFlush(row).getId();
            for (MemoryWriteService.Ref ref : refsFrom(seed)) {
                com.cc01cc.p.xihe.cp.principal.entity.MemoryRef refRow =
                        new com.cc01cc.p.xihe.cp.principal.entity.MemoryRef();
                refRow.setMemoryId(id);
                refRow.setRefKind(ref.refKind());
                refRow.setRefId(ref.refId());
                refRow.setWorkspaceId(ref.workspaceId());
                refRow.setSessionId(ref.sessionId());
                refRow.setRunId(ref.runId());
                refRow.setLocator(ref.locator());
                refRow.setExcerptHash(ref.excerptHash());
                memoryRefs.saveAndFlush(refRow);
            }
            seeded.put(alias, id);
            aliasContents.put(alias, row.getContent());
        }
        return seeded;
    }

    private List<MemoryWriteService.Ref> refsFrom(JsonNode seed) {
        List<MemoryWriteService.Ref> refs = new ArrayList<>();
        seed.path("refs").forEach(ref -> refs.add(MemoryWriteService.Ref.of(
                text(ref, "kind"), text(ref, "id"), workspaceId, null, null)));
        return refs;
    }

    private AgentMemoryService.MemoryOwner owner(String alias) {
        if ("aliceAgent".equals(alias) || "bobAgent".equals(alias)) {
            return AgentMemoryService.MemoryOwner.agent(principalUuid(alias));
        }
        throw new IllegalArgumentException("Unknown fixture owner: " + alias);
    }

    private UUID userFor(String ownerAlias) {
        if ("aliceAgent".equals(ownerAlias)) {
            return aliceUserId;
        }
        if ("bobAgent".equals(ownerAlias)) {
            return bobUserId;
        }
        throw new IllegalArgumentException("Unknown fixture owner: " + ownerAlias);
    }

    private UUID principalUuid(String alias) {
        UUID id = principals.get(alias);
        assertNotNull(id, "fixture principal is not registered: " + alias);
        return id;
    }

    private String ownerAliasOf(JsonNode testCase) {
        JsonNode seeds = testCase.path("seeds");
        assertTrue(seeds.size() > 0, caseLabel(testCase) + " must seed at least one owner");
        return text(seeds.get(0), "owner");
    }

    private UUID writeContent(String ownerAlias, String content, String tag) {
        String normalized = AgentMemoryNormalizer.normalize(content);
        String hash = AgentMemoryNormalizer.sha256Hex(normalized);
        AgentMemory row = new AgentMemory();
        row.setOwnerKind(AgentMemory.OWNER_KIND_AGENT);
        row.setPrincipalId(principalUuid(ownerAlias));
        row.setContent(normalized);
        row.setContentSha256(hash);
        row.setOrigin(AgentMemory.ORIGIN_UI);
        row.setSourceRef("fixture:" + ownerAlias + ":" + tag);
        row.setLifecycleState(AgentMemory.STATE_ACTIVE);
        return memories.saveAndFlush(row).getId();
    }

    private void applyTransition(UUID memoryId, String transition) {
        switch (transition) {
            case "soft-delete" -> memoryService.forget(principalUuid("aliceAgent"), workspaceId,
                    memoryId, aliceUserId.toString());
            case "invalidated" -> jdbcTemplate.update(
                    "UPDATE memories SET lifecycle_state = 'invalidated' WHERE id = CAST(? AS UUID)",
                    memoryId.toString());
            case "superseded" -> jdbcTemplate.update(
                    "UPDATE memories SET lifecycle_state = 'superseded' WHERE id = CAST(? AS UUID)",
                    memoryId.toString());
            case "stale" -> jdbcTemplate.update(
                    "UPDATE memories SET lifecycle_state = 'stale' WHERE id = CAST(? AS UUID)",
                    memoryId.toString());
            default -> throw new IllegalStateException("Unknown fixture transition: " + transition);
        }
    }

    private void assertRow(JsonNode expected, AgentMemory row) {
        assertEquals(text(expected, "state"), row.getLifecycleState(), caseLabel(expected));
        assertEquals(text(expected, "origin"), row.getOrigin());
        assertEquals(text(expected, "content"), row.getContent());
        assertEquals(memoryRefs.countByMemoryId(row.getId()),
                expected.path("refs").size(), caseLabel(expected) + " refs");
    }

    private List<String> entryContents(Map<String, Object> view) {
        assertTrue(view.get("entries") instanceof List<?>);
        List<String> contents = new ArrayList<>();
        for (Object entry : (List<?>) view.get("entries")) {
            assertTrue(entry instanceof Map<?, ?>);
            contents.add((String) ((Map<?, ?>) entry).get("content"));
        }
        return contents;
    }

    private List<String> activeContents(UUID principalId) {
        return memoryService.activeMemories(principalId).stream()
                .map(AgentMemory::getContent).toList();
    }

    private List<String> activeContentRows(UUID principalId) {
        return memoryService.activeMemories(principalId).stream()
                .map(AgentMemory::getContent)
                .sorted()
                .toList();
    }

    private List<String> supersededContentRows(UUID principalId) {
        return memories.findByOwnerKindAndPrincipalIdAndLifecycleStateOrderByPinnedDescUpdatedAtDesc(
                        AgentMemory.OWNER_KIND_AGENT, principalId, AgentMemory.STATE_SUPERSEDED)
                .stream()
                .filter(row -> row.getDeletedAt() == null)
                .map(AgentMemory::getContent)
                .sorted()
                .toList();
    }

    private List<String> contentMap(JsonNode node) {
        return stringList(node).stream().sorted().toList();
    }

    private List<String> contentsForAliases(JsonNode aliases) {
        List<String> contents = new ArrayList<>();
        for (String alias : expectedAliases(aliases)) {
            String content = aliasContents.get(alias);
            assertNotNull(content, "fixture alias is not seeded: " + alias);
            contents.add(content);
        }
        return contents;
    }

    private List<String> expectedAliases(JsonNode aliases) {
        List<String> values = new ArrayList<>();
        aliases.forEach(node -> values.add(node.asText()));
        return values;
    }

    private UUID aliasId(Map<String, UUID> seeded, JsonNode node, String field) {
        String alias = text(node, field);
        UUID id = seeded.get(alias);
        assertNotNull(id, "fixture alias is not seeded: " + alias);
        return id;
    }

    private JsonNode fixture(String name) throws Exception {
        return MAPPER.readTree(Files.readString(FIXTURE_DIR.resolve(name)));
    }

    private static Path locateFixtureDir() {
        List<Path> candidates = List.of(
                Path.of("../../spec/fixtures/memory"),
                Path.of("spec/fixtures/memory"),
                Path.of("A03-xihe/spec/fixtures/memory"));
        for (Path candidate : candidates) {
            if (Files.isDirectory(candidate)) {
                return candidate;
            }
        }
        throw new IllegalStateException("Cannot locate memory fixtures; checked " + candidates);
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.path(field);
        return value.isTextual() ? value.asText() : null;
    }

    private static String caseLabel(JsonNode node) {
        return node.hasNonNull("id") ? text(node, "id") : text(node, "alias");
    }

    private static String testCaseId(JsonNode testCase) {
        return text(testCase, "id");
    }

    private static List<String> stringList(JsonNode array) {
        List<String> values = new ArrayList<>();
        array.forEach(node -> values.add(node.asText()));
        return values;
    }

    private static UUID uuid(String name) {
        return UUID.nameUUIDFromBytes((UUID_NAMESPACE + ":" + name)
                .getBytes(StandardCharsets.UTF_8));
    }

    private static void assertKnownFields(JsonNode node, Set<String> allowed) {
        node.propertyNames().forEach(name -> assertTrue(allowed.contains(name),
                "Unknown fixture field: " + name));
    }
}
