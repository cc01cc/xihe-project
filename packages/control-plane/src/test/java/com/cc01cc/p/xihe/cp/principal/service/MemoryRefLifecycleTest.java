package com.cc01cc.p.xihe.cp.principal.service;


import com.cc01cc.p.xihe.cp.support.TestWorkspaceCleanup;

import com.cc01cc.p.xihe.cp.AbstractReusableIntegrationTest;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.principal.entity.AgentMemory;
import com.cc01cc.p.xihe.cp.principal.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
import com.cc01cc.p.xihe.cp.principal.entity.MemoryRef;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.integration.WorkspaceFixture;
import com.cc01cc.p.xihe.cp.principal.repository.AgentMemoryRepository;
import com.cc01cc.p.xihe.cp.principal.repository.AgentPrincipalRepository;
import com.cc01cc.p.xihe.cp.policy.repository.AuthorizationGrantRepository;
import com.cc01cc.p.xihe.cp.chat.repository.ChatRunRepository;
import com.cc01cc.p.xihe.cp.principal.repository.MemoryRefRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionRepository;
import com.cc01cc.p.xihe.cp.auth.repository.UserRepository;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceRepository;
import com.cc01cc.p.xihe.cp.support.TestAgentPrincipals;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.JsonNodeFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * task-2007 on a real PostgreSQL: a source resource disappearing must invalidate the memories that
 * referenced it, keep both the memory and its ref rows, and never inject the invalidated text.
 *
 * <p>The three coordinate modes are exercised separately because they use different columns:
 * {@code (ref_kind, ref_id)} for immutable resource names, {@code session_id} and {@code run_id} for
 * foreign-key coordinates. The tests seed real Session/ChatRun rows so the {@code memory_refs} foreign
 * keys are exercised, rather than inserting orphan UUIDs that an ordinary database would reject.</p>
 */
class MemoryRefLifecycleTest extends AbstractReusableIntegrationTest {

    @Autowired private AgentMemoryService memoryService;
    @Autowired private AgentMemoryInjectionService injection;
    @Autowired private AgentMemoryRepository memories;
    @Autowired private MemoryRefRepository memoryRefs;
    @Autowired private AgentPrincipalRepository principalRepository;
    @Autowired private UserRepository userRepository;
    @Autowired private WorkspaceRepository workspaceRepository;
    @Autowired private AuthorizationGrantRepository grantRepository;
    @Autowired private SessionRepository sessionRepository;
    @Autowired private ChatRunRepository chatRunRepository;
    @Autowired private WorkspaceFixture workspaceFixture;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private JdbcTemplate jdbcTemplate;

    private UUID userId;
    private UUID principalId;
    private UUID workspaceId;
    private UUID sessionId;
    private UUID runId;

    @AfterEach
    void cleanFixtures() {
        jdbcTemplate.update("DELETE FROM audit_logs WHERE resource_type = 'agent_memory'");
        jdbcTemplate.update("DELETE FROM memory_refs");
        memories.deleteAll();
        if (runId != null) {
            chatRunRepository.deleteById(runId);
            runId = null;
        }
        if (sessionId != null) {
            sessionRepository.deleteById(sessionId);
            sessionId = null;
        }
        if (principalId != null) {
            grantRepository.deleteAll(
                    grantRepository.findBySubjectTypeAndSubjectId("agent_principal", principalId));
            principalRepository.deleteById(principalId);
            principalId = null;
        }
        if (workspaceId != null) {
            workspaceFixture.unbindWorkspace(workspaceId);
            TestWorkspaceCleanup.deleteWorkspace(jdbcTemplate, workspaceId);
            workspaceId = null;
        }
        if (userId != null) {
            jdbcTemplate.update("DELETE FROM audit_logs WHERE user_id = CAST(? AS UUID)",
                    userId.toString());
            grantRepository.deleteAll(grantRepository.findBySubjectTypeAndSubjectId("user", userId));
            userRepository.deleteById(userId);
            userId = null;
        }
    }

    @Test
    void deletingAFileRefInvalidatesItsMemoryAndStopsInjection() {
        fixture();
        AgentMemory memory = memoryService.remember(write(
                "Use the release checklist in docs/release.md", "user-1",
                MemoryWriteService.Ref.of(MemoryRef.REF_KIND_FILE, "docs/release.md", workspaceId,
                        null, null)));
        assertTrue(containsContent(injection.snapshot(principalId, workspaceId, 24, 4_000),
                memory.getContent()));

        int changed = memoryService.invalidateReferencedMemories(
                AgentMemoryService.RefInvalidation.forRef(MemoryRef.REF_KIND_FILE,
                        "docs/release.md").withReason("file_deleted"), workspaceId, userId.toString());

        assertEquals(1, changed);
        assertInvalidAndStillReadable(memory.getId());
        Map<String, Object> view = injection.snapshot(principalId, workspaceId, 24, 4_000);
        assertFalse(containsContent(view, memory.getContent()),
                "an invalidated row must not be injected");
        assertEquals(1, memoryRefs.countByMemoryId(memory.getId()),
                "the ref row is the surviving evidence, not a row to delete");
    }

    @Test
    void deletingASessionRefUsesTheColumnPredicateAndLeavesAnotherSessionIntact() {
        fixture();
        UUID otherSession = createSession("Other source session");
        AgentMemory fromThisSession = memoryService.remember(write(
                "This session taught the release rule", "user-1",
                MemoryWriteService.Ref.of(MemoryRef.REF_KIND_SESSION, "this-session", workspaceId,
                        sessionId, null)));
        AgentMemory fromOtherSession = memoryService.remember(write(
                "The other session taught a different rule", "user-2",
                MemoryWriteService.Ref.of(MemoryRef.REF_KIND_SESSION, "other-session", workspaceId,
                        otherSession, null)));

        int changed = memoryService.invalidateReferencedMemories(
                AgentMemoryService.RefInvalidation.forSession(sessionId), workspaceId,
                userId.toString());

        assertEquals(1, changed);
        assertInvalidAndStillReadable(fromThisSession.getId());
        assertEquals(AgentMemory.STATE_ACTIVE,
                memories.findById(fromOtherSession.getId()).orElseThrow().getLifecycleState(),
                "only the deleted session's refs may be invalidated");
        sessionRepository.deleteById(otherSession);
    }

    @Test
    void deletingARunRefUsesTheRunColumnPredicate() {
        fixture();
        AgentMemory memory = memoryService.remember(write(
                "The run produced a releasable build", "user-1",
                MemoryWriteService.Ref.of(MemoryRef.REF_KIND_RUN, "the-run", workspaceId, null,
                        runId)));

        int changed = memoryService.invalidateReferencedMemories(
                AgentMemoryService.RefInvalidation.forRun(runId).withReason("run_purged"),
                workspaceId, userId.toString());

        assertEquals(1, changed);
        assertInvalidAndStillReadable(memory.getId());
        assertEquals("run_purged", auditDetail(memory.getId()).get("reason"));
    }

    @Test
    void aSoftDeletedMemoryIsNotCountedOrRewrittenByRefInvalidation() {
        fixture();
        AgentMemory memory = memoryService.remember(write(
                "Forget this later", "user-1",
                MemoryWriteService.Ref.of(MemoryRef.REF_KIND_OTHER, "doc-a", null, null, null)));
        memoryService.forget(principalId, workspaceId, memory.getId(), userId.toString());

        int changed = memoryService.invalidateReferencedMemories(
                AgentMemoryService.RefInvalidation.forRef(MemoryRef.REF_KIND_OTHER, "doc-a"),
                workspaceId, userId.toString());

        assertEquals(0, changed);
        AgentMemory row = memories.findById(memory.getId()).orElseThrow();
        assertNotNull(row.getDeletedAt());
        assertEquals(AgentMemory.STATE_ACTIVE, row.getLifecycleState(),
                "the archive is already terminal; invalidation must not rewrite it");
        assertEquals(0, auditCount(AgentMemoryService.AUDIT_INVALIDATED));
    }

    @Test
    void invalidationIsIdempotentAndRejectsMixedCoordinates() {
        fixture();
        AgentMemory memory = memoryService.remember(write(
                "Single source", "user-1",
                MemoryWriteService.Ref.of(MemoryRef.REF_KIND_OTHER, "source-1", null, null,
                        null)));

        assertEquals(1, memoryService.invalidateReferencedMemories(
                AgentMemoryService.RefInvalidation.forRef(MemoryRef.REF_KIND_OTHER, "source-1"),
                workspaceId, userId.toString()));
        assertEquals(0, memoryService.invalidateReferencedMemories(
                AgentMemoryService.RefInvalidation.forRef(MemoryRef.REF_KIND_OTHER, "source-1"),
                workspaceId, userId.toString()));
        assertEquals(AgentMemory.STATE_INVALIDATED,
                memories.findById(memory.getId()).orElseThrow().getLifecycleState());
        assertEquals(1, auditCount(AgentMemoryService.AUDIT_INVALIDATED));

        CpApiException mixed = assertThrows(CpApiException.class,
                () -> memoryService.invalidateReferencedMemories(
                        new AgentMemoryService.RefInvalidation(MemoryRef.REF_KIND_OTHER, "source-1",
                                sessionId, null, null), workspaceId, userId.toString()));
        assertEquals("INVALID_REQUEST", mixed.getCode());
    }

    @Test
    void theSameContentCanBeRewrittenAfterTheReferencedSourceDisappears() {
        fixture();
        AgentMemory old = memoryService.remember(write(
                "Use the release checklist", "user-1",
                MemoryWriteService.Ref.of(MemoryRef.REF_KIND_FILE, "docs/release.md", null, null,
                        null)));
        memoryService.invalidateReferencedMemories(
                AgentMemoryService.RefInvalidation.forRef(MemoryRef.REF_KIND_FILE,
                        "docs/release.md"), workspaceId, userId.toString());

        AgentMemory replacement = memoryService.remember(write(
                "Use the release checklist", "cmd-2",
                MemoryWriteService.Ref.of(MemoryRef.REF_KIND_FILE, "docs/release-v2.md", null,
                        null, null)));

        assertFalse(replacement.getId().equals(old.getId()));
        assertEquals(2, memories.count());
        assertEquals(AgentMemory.STATE_INVALIDATED,
                memories.findById(old.getId()).orElseThrow().getLifecycleState());
        assertEquals(AgentMemory.STATE_ACTIVE, replacement.getLifecycleState());
        assertEquals(List.of(replacement.getId()), memoryService.activeMemories(principalId)
                .stream().map(AgentMemory::getId).toList());
    }

    @Test
    void invalidatingOneRefMarksItsMemoryInvalidatedAndKeepsTheWholeRow() {
        fixture();
        AgentMemory referenced = memoryService.remember(new AgentMemoryService.MemoryWrite(
                AgentMemoryService.MemoryOwner.agent(principalId), workspaceId,
                "Use the release checklist", AgentMemory.ORIGIN_UI, "user-1", true,
                userId.toString(), List.of(MemoryWriteService.Ref.of(MemoryRef.REF_KIND_FILE,
                        "docs/release.md", null, null, null))));
        AgentMemory notReferenced = memoryService.remember(write(
                "Deploys happen on Fridays", "user-2",
                MemoryWriteService.Ref.of(MemoryRef.REF_KIND_OTHER, "unrelated", null, null,
                        null)));

        int changed = memoryService.invalidateReferencedMemories(
                AgentMemoryService.RefInvalidation.forRef(MemoryRef.REF_KIND_FILE,
                        "docs/release.md").withReason("file_deleted"),
                workspaceId, userId.toString());

        assertEquals(1, changed);
        AgentMemory invalidated = memories.findById(referenced.getId()).orElseThrow();
        assertEquals(AgentMemory.STATE_INVALIDATED, invalidated.getLifecycleState(),
                "a deleted source must be a terminal invalidation, not a transient stale");
        assertFalse(invalidated.isPinned(), "V267 pinned => active, so invalidation must unpin");
        assertNull(invalidated.getPinnedBy());
        assertNull(invalidated.getDeletedAt(), "the row must stay in place for audit");
        assertEquals(1, memoryRefs.countByMemoryId(referenced.getId()),
                "the provenance row stays as evidence of what was referenced");
        assertEquals(AgentMemory.STATE_ACTIVE,
                memories.findById(notReferenced.getId()).orElseThrow().getLifecycleState(),
                "an unrelated memory must not be touched");
        assertEquals(1, auditCount(AgentMemoryService.AUDIT_INVALIDATED));
        assertTrue(memoryService.activeMemories(principalId).stream()
                .noneMatch(row -> row.getId().equals(referenced.getId())));
    }

    @Test
    void invalidatingASessionCoordinatesByColumnAndIsIdempotent() {
        fixture();
        AgentMemory first = memoryService.remember(write(
                "Session A note", "user-1",
                MemoryWriteService.Ref.of(MemoryRef.REF_KIND_SESSION, "a", null, sessionId, null)));
        AgentMemory second = memoryService.remember(write(
                "Session B note", "user-2",
                MemoryWriteService.Ref.of(MemoryRef.REF_KIND_SESSION, "b", null,
                        createSession("Second source"), null)));

        int changed = memoryService.invalidateReferencedMemories(
                AgentMemoryService.RefInvalidation.forSession(sessionId), workspaceId,
                userId.toString());
        assertEquals(1, changed);
        assertEquals(AgentMemory.STATE_INVALIDATED,
                memories.findById(first.getId()).orElseThrow().getLifecycleState());
        assertEquals(AgentMemory.STATE_ACTIVE,
                memories.findById(second.getId()).orElseThrow().getLifecycleState());

        assertEquals(0, memoryService.invalidateReferencedMemories(
                        AgentMemoryService.RefInvalidation.forSession(sessionId), workspaceId,
                        userId.toString()),
                "a repeated disappearance must not append a second invalidation audit");
        assertEquals(1, auditCount(AgentMemoryService.AUDIT_INVALIDATED));
    }

    @Test
    void invalidationRejectsAmbiguousOrIncompleteCoordinates() {
        fixture();
        CpApiException ambiguous = assertThrows(CpApiException.class,
                () -> memoryService.invalidateReferencedMemories(
                        new AgentMemoryService.RefInvalidation(MemoryRef.REF_KIND_FILE, "f",
                                UUID.randomUUID(), null, null), workspaceId, userId.toString()));
        assertEquals("INVALID_REQUEST", ambiguous.getCode());

        CpApiException empty = assertThrows(CpApiException.class,
                () -> memoryService.invalidateReferencedMemories(
                        new AgentMemoryService.RefInvalidation(null, null, null, null, null),
                        workspaceId, userId.toString()));
        assertEquals("INVALID_REQUEST", empty.getCode());

        CpApiException badKind = assertThrows(CpApiException.class,
                () -> memoryService.invalidateReferencedMemories(
                        AgentMemoryService.RefInvalidation.forRef("profile", "x"), workspaceId,
                        userId.toString()));
        assertEquals("INVALID_REQUEST", badKind.getCode());
    }

    @Test
    void anExplicitOwnerKeepsAnotherPrincipalsSameNamedRefOutOfTheInvalidation() {
        fixture();
        UUID otherPrincipal = savePrincipal("Other memory owner", userId);
        AgentMemory mine = memoryService.remember(write(
                "My source note", "user-1",
                MemoryWriteService.Ref.of(MemoryRef.REF_KIND_FILE, "shared-name", null, null,
                        null)));
        AgentMemory theirs = memoryService.remember(new AgentMemoryService.MemoryWrite(
                AgentMemoryService.MemoryOwner.agent(otherPrincipal), workspaceId,
                "Their source note", AgentMemory.ORIGIN_UI, "user-2", false, userId.toString(),
                List.of(MemoryWriteService.Ref.of(MemoryRef.REF_KIND_FILE, "shared-name", null,
                        null, null))));

        int changed = memoryService.invalidateReferencedMemories(
                AgentMemoryService.RefInvalidation.forRef(MemoryRef.REF_KIND_FILE, "shared-name"),
                AgentMemoryService.MemoryOwner.agent(principalId), workspaceId, userId.toString());

        assertEquals(1, changed);
        assertEquals(AgentMemory.STATE_INVALIDATED,
                memories.findById(mine.getId()).orElseThrow().getLifecycleState());
        assertEquals(AgentMemory.STATE_ACTIVE,
                memories.findById(theirs.getId()).orElseThrow().getLifecycleState(),
                "same ref coordinates across principals are not one authorization scope");
        principalRepository.deleteById(otherPrincipal);
    }

    @Test
    void anUnknownOwnerKindIsRejectedInsteadOfMatchingEverything() {
        fixture();
        AgentMemory memory = memoryService.remember(write(
                "Owned note", "user-1",
                MemoryWriteService.Ref.of(MemoryRef.REF_KIND_OTHER, "source-x", null, null, null)));
        CpApiException unknown = assertThrows(CpApiException.class,
                () -> memoryService.invalidateReferencedMemories(
                        AgentMemoryService.RefInvalidation.forRef(MemoryRef.REF_KIND_OTHER,
                                "source-x"),
                        new AgentMemoryService.MemoryOwner("organisation", null, null, null),
                        workspaceId, userId.toString()));
        assertEquals("INVALID_REQUEST", unknown.getCode());
        assertEquals(AgentMemory.STATE_ACTIVE,
                memories.findById(memory.getId()).orElseThrow().getLifecycleState());
    }

    @Test
    void deletingARefRowInvalidatesTheMemoryAtTheDatabaseBoundary() {
        fixture();
        AgentMemory memory = memoryService.remember(new AgentMemoryService.MemoryWrite(
                AgentMemoryService.MemoryOwner.agent(principalId), workspaceId,
                "Pinned source note", AgentMemory.ORIGIN_UI, "user-1", true,
                userId.toString(), List.of(MemoryWriteService.Ref.of(MemoryRef.REF_KIND_FILE,
                        "docs/raw-delete.md", null, null, null))));
        UUID refRowId = memoryRefs.findByMemoryIdOrderByCreatedAtAsc(memory.getId())
                .getFirst().getId();

        int deleted = jdbcTemplate.update("DELETE FROM memory_refs WHERE id = CAST(? AS UUID)",
                refRowId.toString());

        assertEquals(1, deleted);
        AgentMemory row = memories.findById(memory.getId()).orElseThrow();
        assertEquals(AgentMemory.STATE_INVALIDATED, row.getLifecycleState(),
                "raw-SQL ref deletion is the task-1919 observed gap; the DB trigger must close it");
        assertFalse(row.isPinned(), "V267 pinned => active, so the trigger must unpin");
        assertNull(row.getPinnedBy());
        assertNull(row.getDeletedAt(), "the memory row survives; only its lifecycle changes");
        assertFalse(containsContent(injection.snapshot(principalId, workspaceId, 24, 4_000),
                memory.getContent()));
        assertEquals(0, memoryRefs.countByMemoryId(memory.getId()),
                "the ref row is the deleted resource; its absence must not delete the memory");
    }

    @Test
    void deletingASessionInvalidatesItsMemoryAtTheDatabaseBoundary() {
        fixture();
        UUID sourceSession = createSession("Boundary source session");
        AgentMemory memory = memoryService.remember(write(
                "Session boundary note", "user-1",
                MemoryWriteService.Ref.of(MemoryRef.REF_KIND_SESSION, "boundary-session", null,
                        sourceSession, null)));

        sessionRepository.deleteById(sourceSession);

        AgentMemory row = memories.findById(memory.getId()).orElseThrow();
        assertEquals(AgentMemory.STATE_INVALIDATED, row.getLifecycleState(),
                "V267's session FK is ON DELETE SET NULL; the session trigger must invalidate first");
        assertFalse(containsContent(injection.snapshot(principalId, workspaceId, 24, 4_000),
                memory.getContent()));
        assertEquals(1, memoryRefs.countByMemoryId(memory.getId()),
                "the ref row survives the FK action as evidence of the source");
    }

    @Test
    void deletingARunInvalidatesItsMemoryAtTheDatabaseBoundary() {
        fixture();
        AgentMemory memory = memoryService.remember(write(
                "Run boundary note", "user-1",
                MemoryWriteService.Ref.of(MemoryRef.REF_KIND_RUN, "boundary-run", null, null,
                        runId)));

        chatRunRepository.deleteById(runId);
        runId = null;

        AgentMemory row = memories.findById(memory.getId()).orElseThrow();
        assertEquals(AgentMemory.STATE_INVALIDATED, row.getLifecycleState(),
                "V267's run FK is ON DELETE SET NULL; the run trigger must invalidate first");
        assertFalse(containsContent(injection.snapshot(principalId, workspaceId, 24, 4_000),
                memory.getContent()));
    }

    // ---------------------------------------------------------------------------------------
    // fixtures / helpers
    // ---------------------------------------------------------------------------------------

    private AgentMemoryService.MemoryWrite write(String content, String sourceRef,
                                                 MemoryWriteService.Ref ref) {
        return new AgentMemoryService.MemoryWrite(
                new AgentMemoryService.MemoryOwner(AgentMemory.OWNER_KIND_AGENT, null, principalId,
                        null), workspaceId, content, AgentMemory.ORIGIN_TOOL, sourceRef, false,
                userId.toString(), List.of(ref));
    }

    private void assertInvalidAndStillReadable(UUID memoryId) {
        AgentMemory row = memories.findById(memoryId).orElseThrow();
        assertEquals(AgentMemory.STATE_INVALIDATED, row.getLifecycleState());
        assertNull(row.getDeletedAt(), "the memory row survives; only its lifecycle changes");
        assertFalse(row.isPinned());
        assertEquals(1, auditCount(AgentMemoryService.AUDIT_INVALIDATED));
    }

    private Map<String, Object> auditDetail(UUID memoryId) {
        String json = jdbcTemplate.queryForObject(
                "SELECT details FROM audit_logs WHERE action = ? AND CAST(resource_id AS VARCHAR) = ?",
                String.class, AgentMemoryService.AUDIT_INVALIDATED, memoryId.toString());
        try {
            return objectMapper.readValue(json, new tools.jackson.core.type.TypeReference<Map<String, Object>>() {});
        } catch (Exception cause) {
            throw new IllegalStateException("cannot read the invalidation audit detail", cause);
        }
    }

    private int auditCount(String action) {
        return jdbcTemplate.queryForObject(
                "SELECT count(*) FROM audit_logs WHERE action = ?", Integer.class, action);
    }

    @SuppressWarnings("unchecked")
    private static boolean containsContent(Map<String, Object> view, String content) {
        List<Map<String, Object>> entries = (List<Map<String, Object>>) view.get("entries");
        return entries != null && entries.stream()
                .anyMatch(entry -> content.equals(entry.get("content")));
    }

    private void fixture() {
        User user = userRepository.saveAndFlush(new User(
                "memory-ref-life-" + UUID.randomUUID() + "@test.com", "hash",
                "Memory ref lifecycle owner"));
        userId = user.getId();
        principalId = savePrincipal("Memory ref lifecycle principal", userId);
        workspaceId = workspaceFixture.createOwnedWorkspace("Memory ref lifecycle ws",
                userId.toString()).getId();
        sessionId = createSession("Source session");
        runId = createRun(sessionId);
    }

    private UUID createSession(String title) {
        Session session = new Session(workspaceId.toString(), userId.toString(), title);
        session.setId(UUID.randomUUID());
        // This fixture Session is only a memory_refs foreign-key target, not a config-depth subject.
        // Build the minimal legal snapshot locally so the test does not depend on another lane's
        // un-merged test helper; V208 only requires a non-null JSON object here.
        session.setConfigSnapshot(JsonNodeFactory.instance.objectNode());
        return sessionRepository.saveAndFlush(session).getId();
    }

    private UUID createRun(UUID session) {
        ChatRun run = new ChatRun(UUID.randomUUID().toString(), session.toString(),
                userId.toString(), workspaceId.toString(), "idem-" + UUID.randomUUID(),
                "hash", "openai", "gpt-test", "none", "succeeded");
        return chatRunRepository.saveAndFlush(run).getId();
    }

    private UUID savePrincipal(String name, UUID owner) {
        AgentPrincipal principal = TestAgentPrincipals.newUserAgentPrincipal(owner);
        principal.setName(name);
        principal.setCreatedByUserId(owner.toString());
        principal.setTemplateSnapshot(objectMapper.createObjectNode());
        return principalRepository.saveAndFlush(principal).getId();
    }
}
