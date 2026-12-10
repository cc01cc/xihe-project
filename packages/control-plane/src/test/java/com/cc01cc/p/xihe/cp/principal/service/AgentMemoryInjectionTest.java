package com.cc01cc.p.xihe.cp.principal.service;


import com.cc01cc.p.xihe.cp.support.TestWorkspaceCleanup;

import com.cc01cc.p.xihe.cp.support.TestAgentPrincipals;
import com.cc01cc.p.xihe.cp.AbstractReusableIntegrationTest;
import com.cc01cc.p.xihe.cp.principal.entity.AgentMemory;
import com.cc01cc.p.xihe.cp.principal.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.integration.WorkspaceFixture;
import com.cc01cc.p.xihe.cp.principal.repository.AgentMemoryRepository;
import com.cc01cc.p.xihe.cp.principal.repository.AgentPrincipalRepository;
import com.cc01cc.p.xihe.cp.policy.repository.AuthorizationGrantRepository;
import com.cc01cc.p.xihe.cp.auth.repository.UserRepository;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceRepository;
import tools.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * PLAN-0629 M1-4 (A②/④): the per-run memory snapshot CP hands to the Agent's system slot.
 *
 * <p>Eight frozen cases: empty / candidate-only / pinned first / profile before fact / maxEntries /
 * maxTokens / same principal in another workspace / soft-deleted. The snapshot is asserted as plain
 * JSON (no Jackson-2 node reaches it — 0633 C1).</p>
 */
class AgentMemoryInjectionTest extends AbstractReusableIntegrationTest {

    @Autowired private AgentMemoryInjectionService injection;
    @Autowired private AgentMemoryRepository memories;
    @Autowired private AgentPrincipalRepository principalRepository;
    @Autowired private UserRepository userRepository;
    @Autowired private WorkspaceRepository workspaceRepository;
    @Autowired private AuthorizationGrantRepository grantRepository;
    @Autowired private WorkspaceFixture workspaceFixture;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private JdbcTemplate jdbcTemplate;

    private UUID userId;
    private UUID principalId;
    private UUID workspaceId;
    private UUID otherWorkspaceId;

    @AfterEach
    void cleanFixtures() {
        memories.deleteAll();
        if (principalId != null) {
            grantRepository.deleteAll(
                    grantRepository.findBySubjectTypeAndSubjectId("agent_principal", principalId));
            principalRepository.deleteById(principalId);
            principalId = null;
        }
        for (UUID workspace : new UUID[] {workspaceId, otherWorkspaceId}) {
            if (workspace != null) {
                workspaceFixture.unbindWorkspace(workspace);
                TestWorkspaceCleanup.deleteWorkspace(jdbcTemplate, workspace);
            }
        }
        workspaceId = null;
        otherWorkspaceId = null;
        if (userId != null) {
            jdbcTemplate.update("DELETE FROM audit_logs WHERE user_id = CAST(? AS UUID)", userId.toString());
            grantRepository.deleteAll(grantRepository.findBySubjectTypeAndSubjectId("user", userId));
            userRepository.deleteById(userId);
            userId = null;
        }
    }

    @Test
    void emptyMemoryInjectsNothing() {
        fixture();
        Map<String, Object> view = injection.snapshot(principalId, workspaceId, 24, 4_000);
        assertEquals(AgentMemoryInjectionService.STATUS_EMPTY, view.get("status"));
        assertTrue(entries(view).isEmpty());
        assertEquals(false, view.get("truncated"));
        assertTrue(diagnostics(view).contains(AgentMemoryInjectionService.DIAGNOSTIC_NO_MEMORIES),
                "PLAN-0678 T2.3: an empty injection must say `no_memories`, not stay silent");
    }

    @Test
    void viewIsSelfDescribingForTheAgentSlot() {
        // PLAN-0629 M1-5: the Agent fills ${xh.agent_memory} by matching this tag, exactly like
        // ${xh.skill_catalog} matches SkillCatalogSourceService.SOURCE. Losing it would make the
        // slot silently empty while CP thinks it handed memory over.
        fixture();
        assertEquals(AgentMemoryInjectionService.SOURCE,
                injection.snapshot(principalId, workspaceId, 24, 4_000).get("source"));
        assertEquals(AgentMemoryInjectionService.SOURCE,
                AgentMemoryInjectionService.unavailable(24, 4_000, "missing_agent_principal").get("source"));
    }

    @Test
    void candidateRowsAreNeverInjected() {
        fixture();
        // A passive write may only land as a candidate (V99 CHECK); v1 must not inject it.
        saveMemory("candidate assertion", AgentMemory.ORIGIN_PASSIVE_SUMMARY,
                AgentMemory.STATE_CANDIDATE, false, 1, null);
        Map<String, Object> view = injection.snapshot(principalId, workspaceId, 24, 4_000);
        assertEquals(AgentMemoryInjectionService.STATUS_EMPTY, view.get("status"));
        assertTrue(entries(view).isEmpty(), "a candidate is not part of the injected memory");
        assertTrue(diagnostics(view).contains(AgentMemoryInjectionService.DIAGNOSTIC_NO_MEMORIES));
    }

    @Test
    void pinnedRowsComeFirst() {
        fixture();
        saveMemory("newer unpinned", AgentMemory.ORIGIN_UI, AgentMemory.STATE_ACTIVE, false, 3, null);
        saveMemory("older pinned", AgentMemory.ORIGIN_UI, AgentMemory.STATE_ACTIVE, true, 1, null);
        List<String> contents = contents(injection.snapshot(principalId, workspaceId, 24, 4_000));
        assertEquals(List.of("older pinned", "newer unpinned"), contents);
    }


    @Test
    void maxEntriesTruncatesAndReportsIt() {
        fixture();
        for (int i = 1; i <= 3; i++) {
            saveMemory("assertion " + i, AgentMemory.ORIGIN_UI, AgentMemory.STATE_ACTIVE,
                    false, 5 - i, null);
        }
        Map<String, Object> view = injection.snapshot(principalId, workspaceId, 2, 4_000);
        assertEquals(AgentMemoryInjectionService.STATUS_TRUNCATED, view.get("status"));
        assertEquals(2, entries(view).size());
        assertTrue(diagnostics(view).contains(AgentMemoryInjectionService.DIAGNOSTIC_ENTRY_CAP));
        assertTrue(diagnostics(view).contains(AgentMemoryInjectionService.DIAGNOSTIC_BUDGET_TRIMMED),
                "PLAN-0678 T2.3: trimming has a distinguishable `budget_trimmed` code");
    }

    @Test
    void maxTokensTruncatesAndReportsIt() {
        fixture();
        saveMemory("x".repeat(200), AgentMemory.ORIGIN_UI, AgentMemory.STATE_ACTIVE, false, 2, null);
        saveMemory("y".repeat(200), AgentMemory.ORIGIN_UI, AgentMemory.STATE_ACTIVE, false, 1, null);
        // Each entry estimates ~100 tokens; a 150-token cap admits exactly one.
        Map<String, Object> view = injection.snapshot(principalId, workspaceId, 24, 150);
        assertEquals(AgentMemoryInjectionService.STATUS_TRUNCATED, view.get("status"));
        assertEquals(1, entries(view).size());
        assertTrue(diagnostics(view).contains(AgentMemoryInjectionService.DIAGNOSTIC_TOKEN_CAP));
        assertTrue(diagnostics(view).contains(AgentMemoryInjectionService.DIAGNOSTIC_BUDGET_TRIMMED));
        assertTrue((Integer) view.get("usedTokens") <= 150);
    }

    @Test
    void anotherWorkspaceOfTheSamePrincipalIsInjectedToo() {
        fixture();
        saveMemoryIn("written while working in the other workspace", otherWorkspaceId, 1);
        // V107 (user ruling 2026-11-04): memory belongs to the agent subject, so the same row is
        // injected no matter which workspace the caller is currently working in.
        Map<String, Object> view = injection.snapshot(principalId, workspaceId, 24, 4_000);
        assertEquals(AgentMemoryInjectionService.STATUS_READY, view.get("status"),
                "an agent keeps one memory set across every workspace it is bound to");
        assertEquals(1, entries(view).size());
        assertEquals(1, entries(injection.snapshot(principalId, otherWorkspaceId, 24, 4_000)).size());
    }

    @Test
    void softDeletedRowsAreNotInjected() {
        fixture();
        saveMemory("forgotten assertion", AgentMemory.ORIGIN_UI, AgentMemory.STATE_ACTIVE,
                false, 1, Instant.now());
        Map<String, Object> view = injection.snapshot(principalId, workspaceId, 24, 4_000);
        assertEquals(AgentMemoryInjectionService.STATUS_EMPTY, view.get("status"));
        assertTrue(entries(view).isEmpty());
    }

    @Test
    void staleRowsAreNotInjected() {
        fixture();
        saveMemory("stale assertion", AgentMemory.ORIGIN_UI, AgentMemory.STATE_STALE, false, 1, null);
        Map<String, Object> view = injection.snapshot(principalId, workspaceId, 24, 4_000);
        assertEquals(AgentMemoryInjectionService.STATUS_EMPTY, view.get("status"));
        assertTrue(entries(view).isEmpty(), "a stale row is a lifecycle read failure, not injectable text");
        assertTrue(diagnostics(view).contains(AgentMemoryInjectionService.DIAGNOSTIC_NO_MEMORIES));
    }

    @Test
    void supersededRowsAreNotInjected() {
        fixture();
        saveMemory("superseded assertion", AgentMemory.ORIGIN_UI, AgentMemory.STATE_SUPERSEDED,
                false, 1, null);
        Map<String, Object> view = injection.snapshot(principalId, workspaceId, 24, 4_000);
        assertEquals(AgentMemoryInjectionService.STATUS_EMPTY, view.get("status"));
        assertTrue(entries(view).isEmpty(), "superseded text must never reach the system slot");
    }

    @Test
    void invalidatedRowsAreNotInjectedAndNonInjectableActiveRowsAreAlsoExcluded() {
        fixture();
        saveMemory("invalidated assertion", AgentMemory.ORIGIN_UI, AgentMemory.STATE_INVALIDATED,
                false, 1, null);
        saveMemory("explicitly non-injectable", AgentMemory.ORIGIN_UI, AgentMemory.STATE_ACTIVE,
                false, 2, null);
        List<AgentMemory> rows = memories.findByOwnerKindAndPrincipalIdAndLifecycleStateAndDeletedAtIsNullOrderByPinnedDescUpdatedAtDesc(
                AgentMemory.OWNER_KIND_AGENT, principalId, AgentMemory.STATE_ACTIVE);
        AgentMemory active = rows.getFirst();
        active.setInjectable(false);
        memories.saveAndFlush(active);

        Map<String, Object> view = injection.snapshot(principalId, workspaceId, 24, 4_000);
        assertEquals(AgentMemoryInjectionService.STATUS_EMPTY, view.get("status"));
        assertTrue(entries(view).isEmpty(),
                "the read face excludes invalidated rows and honors the injectable marker");
    }

    @Test
    void rowsOutsideTheirDeclaredWindowAreNotInjectedButStayStored() {
        fixture();
        Instant now = Instant.now();
        saveMemoryWithWindow("expired assertion", now.minus(1, ChronoUnit.HOURS), null, null);
        saveMemoryWithWindow("not yet valid assertion", null, now.plus(1, ChronoUnit.HOURS), null);
        saveMemoryWithWindow("validity already ended assertion", null, null, now.minus(1, ChronoUnit.HOURS));
        saveMemoryWithWindow("currently valid assertion", null, null, now.plus(1, ChronoUnit.HOURS));

        Map<String, Object> view = injection.snapshot(principalId, workspaceId, 24, 4_000);
        assertEquals(List.of("currently valid assertion"), contents(view),
                "expiry/valid_from/valid_to are one read predicate, not three caller-side checks");
        assertEquals(4, memories.count(),
                "a row outside its window stays in the store; only the injection read excludes it");
    }

    // ---------------------------------------------------------------------------------------
    // fixtures / helpers
    // ---------------------------------------------------------------------------------------

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> entries(Map<String, Object> view) {
        return (List<Map<String, Object>>) view.get("entries");
    }

    @SuppressWarnings("unchecked")
    private static List<String> diagnostics(Map<String, Object> view) {
        return (List<String>) view.get("diagnostics");
    }

    private static List<String> contents(Map<String, Object> view) {
        return entries(view).stream().map(entry -> (String) entry.get("content")).toList();
    }

    private void fixture() {
        User user = userRepository.saveAndFlush(new User(
                "memory-injection-" + UUID.randomUUID() + "@test.com", "hash", "Memory injection owner"));
        userId = user.getId();
        principalId = savePrincipal("Injection principal", userId);
        workspaceId = workspaceFixture.createOwnedWorkspace("Memory injection ws", userId.toString()).getId();
        otherWorkspaceId = workspaceFixture.createOwnedWorkspace("Memory injection ws 2",
                userId.toString()).getId();
    }

    private UUID savePrincipal(String name, UUID owner) {
        AgentPrincipal principal = TestAgentPrincipals.newUserAgentPrincipal(owner);
        principal.setName(name);
        principal.setCreatedByUserId(owner.toString());
        principal.setTemplateSnapshot(objectMapper.createObjectNode());
        return principalRepository.saveAndFlush(principal).getId();
    }

    private void saveMemoryIn(String content, UUID workspace, int ageMinutes) {
        saveMemory(content, AgentMemory.ORIGIN_UI, AgentMemory.STATE_ACTIVE, false, ageMinutes, null,
                workspace);
    }

    private void saveMemory(String content, String origin, String status, boolean pinned,
                            int ageMinutes, Instant deletedAt) {
        saveMemory(content, origin, status, pinned, ageMinutes, deletedAt, workspaceId);
    }

    private void saveMemory(String content, String origin, String status, boolean pinned,
                            int ageMinutes, Instant deletedAt, UUID workspace) {
        AgentMemory memory = new AgentMemory();
        memory.setOwnerKind(AgentMemory.OWNER_KIND_AGENT);
        memory.setPrincipalId(principalId);
        memory.setContent(content);
        memory.setContentSha256(AgentMemoryNormalizer.sha256Hex(AgentMemoryNormalizer.normalize(content)));
        memory.setOrigin(origin);
        memory.setSourceRef("test-" + UUID.randomUUID());
        memory.setLifecycleState(status);
        memory.setPinned(pinned);
        memory.setPinnedBy(pinned ? AgentMemory.ORIGIN_UI : null);
        memory.setUpdatedAt(Instant.now().minusSeconds(60L * ageMinutes));
        memory.setDeletedAt(deletedAt);
        memories.saveAndFlush(memory);
    }

    private void saveMemoryWithWindow(String content, Instant expiresAt, Instant validFrom,
                                      Instant validTo) {
        AgentMemory memory = new AgentMemory();
        memory.setOwnerKind(AgentMemory.OWNER_KIND_AGENT);
        memory.setPrincipalId(principalId);
        memory.setContent(content);
        memory.setContentSha256(AgentMemoryNormalizer.sha256Hex(AgentMemoryNormalizer.normalize(content)));
        memory.setOrigin(AgentMemory.ORIGIN_UI);
        memory.setSourceRef("test-" + UUID.randomUUID());
        memory.setLifecycleState(AgentMemory.STATE_ACTIVE);
        memory.setExpiresAt(expiresAt);
        memory.setValidFrom(validFrom);
        memory.setValidTo(validTo);
        memory.setUpdatedAt(Instant.now());
        memories.saveAndFlush(memory);
    }
}
