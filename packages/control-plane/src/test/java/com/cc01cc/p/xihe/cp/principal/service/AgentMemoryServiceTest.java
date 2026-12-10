package com.cc01cc.p.xihe.cp.principal.service;


import com.cc01cc.p.xihe.cp.support.TestWorkspaceCleanup;

import com.cc01cc.p.xihe.cp.support.TestAgentPrincipals;
import com.cc01cc.p.xihe.cp.AbstractReusableIntegrationTest;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.principal.entity.AgentMemory;
import com.cc01cc.p.xihe.cp.principal.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.principal.entity.MemoryRef;
import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.integration.WorkspaceFixture;
import com.cc01cc.p.xihe.cp.principal.repository.AgentMemoryRepository;
import com.cc01cc.p.xihe.cp.principal.repository.AgentPrincipalRepository;
import com.cc01cc.p.xihe.cp.policy.repository.AuthorizationGrantRepository;
import com.cc01cc.p.xihe.cp.principal.repository.MemoryRefRepository;
import com.cc01cc.p.xihe.cp.auth.repository.UserRepository;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceRepository;
import tools.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * PLAN-0629 M1 (V99): the memory service contract on a real PostgreSQL.
 *
 * <p>The rules exercised here are the ones that would silently rot if only reviewed: dedupe keeps one
 * row and the <b>original</b> provenance (Lead ruling: a hit refreshes {@code updated_at} only), soft
 * delete frees the dedupe key, isolation is by the owner tuple, a tool write without refs is a candidate
 * while one with refs may be active, refs are bounded and written in the same transaction, and the v1
 * write surface refuses passive origins / oversized or blank content. Audit assertions double as the
 * "no raw memory content in durable audit" check.</p>
 */
class AgentMemoryServiceTest extends AbstractReusableIntegrationTest {

    @Autowired private AgentMemoryService memoryService;
    @Autowired private AgentMemoryRepository memories;
    @Autowired private MemoryRefRepository memoryRefs;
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
        jdbcTemplate.update("DELETE FROM audit_logs WHERE resource_type = 'agent_memory'");
        if (principalId != null || userId != null) {
            jdbcTemplate.update("DELETE FROM memory_refs");
        }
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
    void aDedupeHitRefreshesUpdatedAtButKeepsTheOriginalProvenance() {
        fixture();
        AgentMemory first = memoryService.remember(write("  Likes concise answers  ",
                AgentMemory.ORIGIN_TOOL, "run-1", false,
                List.of(ref(MemoryRef.REF_KIND_RUN, "run-1"))));

        AgentMemory second = memoryService.remember(write("Likes concise   answers",
                AgentMemory.ORIGIN_UI, "user-1", false));

        assertEquals(first.getId(), second.getId(), "the same assertion must not create a second row");
        assertEquals(1, memories.count());
        assertEquals("Likes concise answers", second.getContent(), "the stored form is normalized");
        assertEquals(AgentMemory.ORIGIN_TOOL, second.getOrigin(),
                "a hit keeps the original origin (the audit records the hitting channel)");
        assertEquals("run-1", second.getSourceRef(),
                "a hit keeps the original source_ref: the assertion did not change");
        assertTrue(second.getUpdatedAt().isAfter(first.getUpdatedAt().minusNanos(1)));
        assertEquals(1, auditCount(AgentMemoryService.AUDIT_CREATED));
        assertEquals(1, auditCount(AgentMemoryService.AUDIT_DEDUPE_HIT));
    }

    @Test
    void forgetIsASoftDeleteThatFreesTheDedupeKey() {
        fixture();
        AgentMemory stored = memoryService.remember(write("Deploys happen on Fridays",
                AgentMemory.ORIGIN_CLI, "cmd-1", false));

        memoryService.forget(principalId, workspaceId, stored.getId(), userId.toString());

        assertTrue(memories.findById(stored.getId()).orElseThrow().getDeletedAt() != null);
        assertTrue(memoryService.activeMemories(principalId).isEmpty(),
                "a forgotten assertion is no longer injected");
        assertEquals(1, auditCount(AgentMemoryService.AUDIT_DELETED));

        AgentMemory rewritten = memoryService.remember(write("Deploys happen on Fridays",
                AgentMemory.ORIGIN_CLI, "cmd-2", false));
        assertFalse(rewritten.getId().equals(stored.getId()),
                "after a soft delete the same content may be remembered again as a live row");
        assertEquals(2, memories.count());
    }

    @Test
    void oneMemorySetIsSharedAcrossWorkspacesOfTheSamePrincipal() {
        fixture();
        AgentMemory first = memoryService.remember(
                write("Deploys happen on Fridays", AgentMemory.ORIGIN_UI, "user-1", false));

        // V107 (user ruling 2026-11-04): the workspace authorizes a write, it does not partition one.
        // The very same sentence written from another workspace is a dedupe hit, not a second row.
        AgentMemory fromOtherWorkspace = memoryService.remember(new AgentMemoryService.MemoryWrite(
                principalId, otherWorkspaceId, "Deploys happen on Fridays",
                AgentMemory.ORIGIN_UI, "user-1", false, userId.toString()));

        assertEquals(1, memories.count(), "one assertion, one row, regardless of workspace");
        assertEquals(first.getId(), fromOtherWorkspace.getId());
        assertEquals(1, memoryService.activeMemories(principalId).size());

        // And a different sentence written from the other workspace is visible from this one.
        memoryService.remember(new AgentMemoryService.MemoryWrite(
                principalId, otherWorkspaceId, "Never bake on release day",
                AgentMemory.ORIGIN_UI, "user-1", false, userId.toString()));
        assertEquals(List.of("Deploys happen on Fridays", "Never bake on release day").size(),
                memoryService.activeMemories(principalId).size());
    }

    @Test
    void onlyTheUiAndCliChannelsMayPinAndPinnedRowsComeFirst() {
        fixture();
        CpApiException toolPin = assertThrows(CpApiException.class, () -> memoryService.remember(
                write("Pinned by tool?", AgentMemory.ORIGIN_TOOL, "run-1", true)));
        assertEquals(HttpStatus.BAD_REQUEST, toolPin.getStatus());
        assertTrue(toolPin.getMessage().contains("ui or cli"));

        memoryService.remember(write("Older but pinned", AgentMemory.ORIGIN_UI, "user-1", true));
        memoryService.remember(write("Newer but not pinned", AgentMemory.ORIGIN_UI, "user-1", false));

        List<AgentMemory> injected = memoryService.activeMemories(principalId);
        assertEquals(2, injected.size());
        assertTrue(injected.getFirst().isPinned(), "injection order is pinned first");
        assertEquals(AgentMemory.ORIGIN_UI, injected.getFirst().getPinnedBy());
    }

    @Test
    void v1RefusesPassiveOriginsAndKeepsTheContentBound() {
        fixture();
        CpApiException passive = assertThrows(CpApiException.class, () -> memoryService.remember(
                write("Candidate text", AgentMemory.ORIGIN_PASSIVE_SUMMARY, "run-1", false)));
        assertEquals(HttpStatus.BAD_REQUEST, passive.getStatus());
        assertTrue(passive.getMessage().contains("passive memory writes are not available in v1"));

        CpApiException blank = assertThrows(CpApiException.class, () -> memoryService.remember(
                write("   \u200B  ", AgentMemory.ORIGIN_UI, "user-1", false)));
        assertEquals("INVALID_REQUEST", blank.getCode());

        CpApiException tooLong = assertThrows(CpApiException.class, () -> memoryService.remember(
                write("x".repeat(AgentMemory.MAX_CONTENT_LENGTH + 1),
                        AgentMemory.ORIGIN_UI, "user-1", false)));
        assertEquals("MEMORY_CONTENT_TOO_LONG", tooLong.getCode());


        assertEquals(0, memories.count(), "no rejected write may reach the table");
    }

    @Test
    void aForeignPrincipalMemoryIdIsIndistinguishableFromAMissingOne() {
        fixture();
        AgentMemory stored = memoryService.remember(write("Scoped row",
                AgentMemory.ORIGIN_UI, "user-1", false));

        // V107: the subject is the boundary, so "foreign" now means another principal — a
        // cross-workspace call of the same principal is legal (see the sharing test above) and must
        // not be turned into a 404, otherwise the ruling would be invisible on the wire.
        UUID foreignPrincipal = savePrincipal("Foreign principal", userId);
        CpApiException error = assertThrows(CpApiException.class, () -> memoryService.forget(
                foreignPrincipal, workspaceId, stored.getId(), userId.toString()));
        assertEquals(HttpStatus.NOT_FOUND, error.getStatus());
        assertEquals("MEMORY_NOT_FOUND", error.getCode());
        assertNull(memories.findById(stored.getId()).orElseThrow().getDeletedAt(),
                "a foreign principal's id must not delete anything");

        memoryService.forget(principalId, otherWorkspaceId, stored.getId(), userId.toString());
        assertNotNull(memories.findById(stored.getId()).orElseThrow().getDeletedAt(),
                "the same principal may archive from any authorizing workspace");

        // The second principal exists only for this test; the shared fixture cleanup deletes users and
        // would trip fk_agent_principals_created_by_user if the row were left behind.
        principalRepository.deleteById(foreignPrincipal);
        principalRepository.flush();
    }

    @Test
    void auditKeepsTheHashAndProvenanceButNeverTheRawContent() {
        fixture();
        String secret = "the user's private sentence";
        AgentMemory stored = memoryService.remember(write(secret,
                AgentMemory.ORIGIN_TOOL, "run-42", false));

        List<String> details = jdbcTemplate.queryForList(
                "SELECT details FROM audit_logs WHERE action = ? AND CAST(resource_id AS VARCHAR) = ?",
                String.class, AgentMemoryService.AUDIT_CREATED, stored.getId().toString());
        assertEquals(1, details.size());
        String detail = details.getFirst();
        assertTrue(detail.contains(stored.getContentSha256()), "the hash identifies the assertion");
        assertTrue(detail.contains("run-42"), "the provenance reference is recorded");
        assertFalse(detail.contains(secret), "raw memory content must never enter durable audit");
    }

    // ---------------------------------------------------------------------------------------
    // PLAN-0629 M1-6: the passive path can only produce candidates (D29-26/27)
    // ---------------------------------------------------------------------------------------

    @Test
    void aPassiveWriteLandsAsACandidateThatIsNeverInjected() {
        fixture();

        Optional<AgentMemory> written = memoryService.rememberPassive(passive("Deploys happen on Fridays", AgentMemory.ORIGIN_PASSIVE_SUMMARY,
                "passive.summary:sess-1:7"));

        assertTrue(written.isPresent(), "a clean passive write must land");
        AgentMemory candidate = written.get();
        assertEquals(AgentMemory.STATE_CANDIDATE, candidate.getLifecycleState(),
                "the passive path writes candidates only");
        assertEquals(AgentMemory.ORIGIN_PASSIVE_SUMMARY, candidate.getOrigin(),
                "the origin records WHICH passive producer wrote it (audit/UI distinction)");
        assertFalse(candidate.isPinned(), "a passive write can never pin (V99: pinned ⇒ active)");
        assertTrue(memoryService.activeMemories(principalId).isEmpty(),
                "a candidate is invisible to the injection read");
        assertEquals(1, memories.count());
        assertEquals(1, auditCount(AgentMemoryService.AUDIT_CREATED));
        assertEquals(0, auditCount(AgentMemoryService.AUDIT_DEDUPE_HIT));
    }

    @Test
    void theDatabaseItselfRefusesAPassiveRowThatIsNotACandidate() {
        fixture();
        // Proof that "passive ⇒ candidate" is a database invariant, not service discipline: this insert
        // bypasses the service entirely and must be rejected by V99's CHECK pair.
        assertThrows(org.springframework.dao.DataAccessException.class, () -> jdbcTemplate.update(
                "INSERT INTO memories (owner_kind, principal_id, content, content_sha256,"
                        + " origin, source_ref, lifecycle_state) VALUES ('agent', CAST(? AS UUID),"
                        + " 'active by hand', ?, 'passive.summary', 'hand-written', 'active')",
                principalId.toString(), "0".repeat(64)));
        assertEquals(0, memories.count(), "the rejected row must not be there");
    }

    @Test
    void anExplicitWritePromotesTheCandidateAndOnlyThenDoesItCount() {
        fixture();
        memoryService.rememberPassive(passive("Prefers concise answers",
                AgentMemory.ORIGIN_PASSIVE_SUMMARY, "passive.summary:sess-2:9"));
        assertTrue(memoryService.activeMemories(principalId).isEmpty(),
                "before promotion the assertion is invisible");

        AgentMemory promoted = memoryService.remember(
                write("Prefers concise answers", AgentMemory.ORIGIN_UI, "user-9", false));

        assertEquals(AgentMemory.STATE_ACTIVE, promoted.getLifecycleState(),
                "only an explicit channel write promotes a candidate");
        assertEquals(AgentMemory.ORIGIN_UI, promoted.getOrigin(),
                "the explicit channel takes over the provenance (a passive origin may not be active)");
        assertEquals("user-9", promoted.getSourceRef());
        assertEquals(1, memories.count(), "promotion updates the row instead of adding a second one");
        assertEquals(List.of(promoted.getId()), memoryService.activeMemories(principalId)
                .stream().map(AgentMemory::getId).toList());
        assertEquals(1, auditCount(AgentMemoryService.AUDIT_PROMOTED));
    }

    @Test
    void aPassiveWriteNeverTouchesAnActiveRow() {
        fixture();
        AgentMemory active = memoryService.remember(
                write("Already in effect", AgentMemory.ORIGIN_UI, "user-1", false));
        var updatedAtBefore = memories.findById(active.getId()).orElseThrow().getUpdatedAt();

        Optional<AgentMemory> passiveHit = memoryService.rememberPassive(passive("Already in effect", AgentMemory.ORIGIN_PASSIVE_JUDGE, "passive.judge:sess-3:1"));

        assertTrue(passiveHit.isEmpty(),
                "a passive write of an already-active assertion is a no-op, not an update");
        assertEquals(1, memories.count());
        assertEquals(updatedAtBefore, memories.findById(active.getId()).orElseThrow().getUpdatedAt(),
                "a passive path must not reorder injection by refreshing an active row's updated_at");
    }

    @Test
    void thePassiveEntryRefusesExplicitOrigins() {
        fixture();
        CpApiException explicit = assertThrows(CpApiException.class, () -> memoryService.rememberPassive(
                passive("Not a passive channel", AgentMemory.ORIGIN_UI, "src-1")));
        assertEquals(HttpStatus.BAD_REQUEST, explicit.getStatus());
        assertTrue(explicit.getMessage().contains("passive memory origin must be one of"),
                "the two entry points may not be mixed: " + explicit.getMessage());
        assertEquals(0, memories.count());
    }

    // ---------------------------------------------------------------------------------------
    // PLAN-0629 M1-5: the in-place edit (PATCH) and the archive read face
    // ---------------------------------------------------------------------------------------

    @Test
    void anEditRehashesInPlaceAndKeepsTheIdentity() {
        fixture();
        AgentMemory stored = memoryService.remember(write("Prefers short answers",
                AgentMemory.ORIGIN_UI, "user-1", false));
        String originalHash = stored.getContentSha256();

        AgentMemory edited = memoryService.update(new AgentMemoryService.MemoryUpdate(
                principalId, workspaceId, stored.getId(), "Prefers  very short   answers", true,
                userId.toString()));

        assertEquals(stored.getId(), edited.getId(), "an edit is not a second row");
        assertEquals(1, memories.count());
        assertEquals("Prefers very short answers", edited.getContent(), "the stored form is normalized");
        assertFalse(originalHash.equals(edited.getContentSha256()),
                "a changed assertion must get a new hash, or dedupe would lie");
        assertEquals(AgentMemoryNormalizer.sha256Hex(edited.getContent()), edited.getContentSha256());
        assertTrue(edited.isPinned());
        assertEquals(AgentMemory.ORIGIN_UI, edited.getPinnedBy(), "V99: only ui|cli may pin");
        assertEquals(AgentMemory.ORIGIN_UI, edited.getOrigin(),
                "an edit keeps the original channel: provenance records where it came from");
        assertEquals(1, auditCount(AgentMemoryService.AUDIT_UPDATED));
    }

    @Test
    void anEditCannotSilentlyBecomeADuplicateAndCannotTouchACandidate() {
        fixture();
        memoryService.remember(write("first assertion", AgentMemory.ORIGIN_UI, "user-1", false));
        AgentMemory second = memoryService.remember(
                write("second assertion", AgentMemory.ORIGIN_UI, "user-1", false));

        CpApiException duplicate = assertThrows(CpApiException.class, () -> memoryService.update(
                new AgentMemoryService.MemoryUpdate(principalId, workspaceId, second.getId(),
                        "first assertion", null, userId.toString())));
        assertEquals(HttpStatus.CONFLICT, duplicate.getStatus());
        assertEquals("MEMORY_DUPLICATE", duplicate.getCode());
        assertEquals("second assertion", memories.findById(second.getId()).orElseThrow().getContent(),
                "a refused edit must not change the row");

        AgentMemory candidate = memoryService.rememberPassive(passive("candidate assertion",
                AgentMemory.ORIGIN_PASSIVE_SUMMARY, "passive.summary:sess-1:1")).orElseThrow();
        CpApiException invisible = assertThrows(CpApiException.class, () -> memoryService.update(
                new AgentMemoryService.MemoryUpdate(principalId, workspaceId, candidate.getId(),
                        "edited candidate", null, userId.toString())));
        assertEquals(HttpStatus.NOT_FOUND, invisible.getStatus(),
                "a candidate is invisible: by id it looks exactly like a missing row");
        assertEquals("MEMORY_NOT_FOUND", invisible.getCode());

        CpApiException nothingToDo = assertThrows(CpApiException.class, () -> memoryService.update(
                new AgentMemoryService.MemoryUpdate(principalId, workspaceId, second.getId(), null, null,
                        userId.toString())));
        assertEquals("INVALID_REQUEST", nothingToDo.getCode());
    }

    @Test
    void theStatusFilterSeparatesInEffectFromArchived() {
        fixture();
        AgentMemory live = memoryService.remember(write("still in effect", AgentMemory.ORIGIN_UI, "user-1", false));
        AgentMemory archived = memoryService.remember(
                write("archived one", AgentMemory.ORIGIN_UI, "user-1", false));
        memoryService.forget(principalId, workspaceId, archived.getId(), userId.toString());

        assertEquals(List.of(live.getId()), memoryService
                .listMemories(principalId, AgentMemoryService.MemoryStatus.ACTIVE)
                .stream().map(AgentMemory::getId).toList());
        assertEquals(List.of(archived.getId()), memoryService
                .listMemories(principalId, AgentMemoryService.MemoryStatus.RETIRED)
                .stream().map(AgentMemory::getId).toList(),
                "the archive must stay readable, or a soft delete looks like data loss");
        assertEquals(2, memoryService
                .listMemories(principalId, AgentMemoryService.MemoryStatus.ALL).size());
        assertTrue(memoryService.activeMemories(principalId).stream()
                        .noneMatch(row -> row.getId().equals(archived.getId())),
                "injection keeps using the live-only finder");
    }

    // ---------------------------------------------------------------------------------------
    // task-2006: structured refs and the tool provenance rule
    // ---------------------------------------------------------------------------------------

    @Test
    void toolWriteWithoutRefsLandsAsCandidateAndWithRefsBecomesActive() {
        fixture();
        AgentMemory candidate = memoryService.remember(
                write("Tool assertion without provenance", AgentMemory.ORIGIN_TOOL, "run-1", false,
                        List.of()));

        assertEquals(AgentMemory.STATE_CANDIDATE, candidate.getLifecycleState(),
                "D-2009: a tool write without a ref must not become injectable");
        assertTrue(memoryService.activeMemories(principalId).isEmpty(),
                "the candidate stays out of injection");
        assertEquals(0, memoryRefs.countByMemoryId(candidate.getId()),
                "a candidate without refs has no provenance rows to invent");

        AgentMemory active = memoryService.remember(
                write("Tool assertion with verified provenance", AgentMemory.ORIGIN_TOOL, "run-2",
                        false, List.of(ref("run", "run-2"))));
        assertEquals(AgentMemory.STATE_ACTIVE, active.getLifecycleState(),
                "a tool write with a ref may be active");
        assertEquals(1, memoryRefs.countByMemoryId(active.getId()));
        assertTrue(memoryService.activeMemories(principalId).stream()
                .anyMatch(row -> row.getId().equals(active.getId())));
    }

    @Test
    void refsAreServerSideAndTheirVocabularyAndBoundsAreEnforced() {
        fixture();
        for (String kind : MemoryRef.REF_KINDS) {
            AgentMemory stored = memoryService.remember(
                    write("Ref kind " + kind, AgentMemory.ORIGIN_UI, "user-1", false,
                            List.of(ref(kind, "resource-" + kind))));
            assertEquals(1, memoryRefs.countByMemoryId(stored.getId()), kind);
        }

        CpApiException badKind = assertThrows(CpApiException.class, () -> memoryService.remember(
                write("Bad kind", AgentMemory.ORIGIN_UI, "user-1", false,
                        List.of(new MemoryWriteService.Ref("profile", "x", null, null, null, null,
                                null)))));
        assertEquals("INVALID_REQUEST", badKind.getCode());
        assertTrue(badKind.getMessage().contains("memory ref kind"));

        CpApiException blankId = assertThrows(CpApiException.class, () -> memoryService.remember(
                write("Blank ref id", AgentMemory.ORIGIN_UI, "user-1", false,
                        List.of(new MemoryWriteService.Ref(MemoryRef.REF_KIND_FILE, " ", null,
                                null, null, null, null)))));
        assertTrue(blankId.getMessage().contains("memory ref id"));

        CpApiException longLocator = assertThrows(CpApiException.class, () -> memoryService.remember(
                write("Long locator", AgentMemory.ORIGIN_UI, "user-1", false,
                        List.of(new MemoryWriteService.Ref(MemoryRef.REF_KIND_FILE, "f",
                                null, null, null, "x".repeat(MemoryRef.MAX_LOCATOR_LENGTH + 1),
                                null)))));
        assertTrue(longLocator.getMessage().contains("locator"));

        CpApiException badHash = assertThrows(CpApiException.class, () -> memoryService.remember(
                write("Bad hash", AgentMemory.ORIGIN_UI, "user-1", false,
                        List.of(new MemoryWriteService.Ref(MemoryRef.REF_KIND_FILE, "f",
                                null, null, null, "path/to/file", "ABC")))));
        assertTrue(badHash.getMessage().contains("excerpt hash"));
        assertEquals(MemoryRef.REF_KINDS.size(), memories.count(),
                "only the valid vocabulary rows may reach the table");
    }

    @Test
    void excerptHashRequiresItsLocatorAndThePairLandsTogether() {
        fixture();
        CpApiException missingLocator = assertThrows(CpApiException.class, () -> memoryService.remember(
                write("Hash without locator", AgentMemory.ORIGIN_UI, "user-1", false,
                        List.of(new MemoryWriteService.Ref(MemoryRef.REF_KIND_FILE, "f",
                                null, null, null, null, "a".repeat(64))))));
        assertTrue(missingLocator.getMessage().contains("locator"));

        AgentMemory stored = memoryService.remember(
                write("Hash with locator", AgentMemory.ORIGIN_UI, "user-1", false,
                        List.of(new MemoryWriteService.Ref(MemoryRef.REF_KIND_FILE, "f",
                                null, null, null, "path/to/file", "b".repeat(64)))));
        var row = memoryRefs.findByMemoryIdOrderByCreatedAtAsc(stored.getId()).getFirst();
        assertEquals("path/to/file", row.getLocator());
        assertEquals("b".repeat(64), row.getExcerptHash());
        assertEquals(1, memoryRefs.countByMemoryId(stored.getId()));
    }

    @Test
    void aRefConstraintFailureRollsTheMemoryBackInsteadOfLeavingAHalfRow() {
        fixture();
        assertThrows(DataAccessException.class, () -> memoryService.remember(
                write("Memory must not survive a failed ref insert", AgentMemory.ORIGIN_UI,
                        "user-1", false,
                        List.of(MemoryWriteService.Ref.of(MemoryRef.REF_KIND_FILE, "file-x",
                                UUID.randomUUID(), null, null)))));
        assertEquals(0, memories.count(), "ref validation failure must not leave a memory row");
        assertEquals(0, memoryRefs.count(), "and it must not leave a ref row either");
    }

    @Test
    void repeatedRefsAreIdempotentWithinOneMemory() {
        fixture();
        AgentMemory first = memoryService.remember(
                write("Same ref twice", AgentMemory.ORIGIN_UI, "user-1", false,
                        List.of(ref(MemoryRef.REF_KIND_FILE, "file-a"),
                                ref(MemoryRef.REF_KIND_FILE, "file-a"))));
        assertEquals(1, memoryRefs.countByMemoryId(first.getId()),
                "identical coordinates collapse to one durable provenance row");

        AgentMemory second = memoryService.remember(
                write("Same ref twice", AgentMemory.ORIGIN_UI, "user-1", false,
                        List.of(ref(MemoryRef.REF_KIND_FILE, "file-a"))));
        assertEquals(first.getId(), second.getId());
        assertEquals(1, memoryRefs.countByMemoryId(first.getId()),
                "a dedupe hit must not append the same provenance again");
    }

    @Test
    void theOwnerShapeIsDerivedAndCrossOwnerHighlightsAreIsolated() {
        fixture();
        AgentMemory agentRow = memoryService.remember(
                write("Agent-owned row", AgentMemory.ORIGIN_UI, "user-1", false,
                        List.of(ref(MemoryRef.REF_KIND_OTHER, "agent-source"))));
        AgentMemory userRow = memoryService.remember(agentUserWrite(
                new AgentMemoryService.MemoryOwner(AgentMemory.OWNER_KIND_USER, userId, null, null),
                "User-owned row"));
        AgentMemory agentUserRow = memoryService.remember(agentUserWrite(
                new AgentMemoryService.MemoryOwner(AgentMemory.OWNER_KIND_AGENT_USER, null,
                        principalId, userId), "User-owned row"));

        assertEquals(3, memories.count(), "the three owner shapes do not share a dedupe key");
        assertEquals(AgentMemory.OWNER_KIND_AGENT, agentRow.getOwnerKind());
        assertEquals(AgentMemory.OWNER_KIND_USER, userRow.getOwnerKind());
        assertEquals(AgentMemory.OWNER_KIND_AGENT_USER, agentUserRow.getOwnerKind());

        CpApiException mismatched = assertThrows(CpApiException.class, () -> memoryService.remember(
                agentUserWrite(new AgentMemoryService.MemoryOwner(AgentMemory.OWNER_KIND_USER,
                        null, principalId, userId), "Mismatched owner")));
        assertEquals("INVALID_REQUEST", mismatched.getCode());
        assertTrue(mismatched.getMessage().contains("owner coordinates"));
    }

    @Test
    void passiveReplayIsIdempotentAndKeepsCandidateOnly() {
        fixture();
        Optional<AgentMemory> first = memoryService.rememberPassive(passive(
                "Passive candidate", AgentMemory.ORIGIN_PASSIVE_SUMMARY,
                "passive.summary:sess-6:1", List.of(ref(MemoryRef.REF_KIND_SESSION,
                        "sess-6"))));
        Optional<AgentMemory> second = memoryService.rememberPassive(passive(
                "Passive candidate", AgentMemory.ORIGIN_PASSIVE_SUMMARY,
                "passive.summary:sess-6:1", List.of(ref(MemoryRef.REF_KIND_SESSION,
                        "sess-6"))));

        assertTrue(first.isPresent());
        assertTrue(second.isPresent());
        assertEquals(first.get().getId(), second.get().getId());
        assertEquals(AgentMemory.STATE_CANDIDATE, second.get().getLifecycleState());
        assertEquals(1, memories.count(), "one session end, one candidate");
        assertEquals(1, memoryRefs.countByMemoryId(first.get().getId()));
        assertTrue(memoryService.activeMemories(principalId).isEmpty());
    }

    @Test
    void invalidatedAndSupersededRowsAreNotReusedByALaterWrite() {
        fixture();
        AgentMemory first = memoryService.remember(
                write("Terminal state row", AgentMemory.ORIGIN_UI, "user-1", false,
                        List.of(ref(MemoryRef.REF_KIND_OTHER, "first-source"))));
        jdbcTemplate.update("UPDATE memories SET lifecycle_state = 'invalidated' WHERE id = CAST(? AS UUID)",
                first.getId().toString());

        AgentMemory second = memoryService.remember(
                write("Terminal state row", AgentMemory.ORIGIN_UI, "user-2", false,
                        List.of(ref(MemoryRef.REF_KIND_OTHER, "second-source"))));
        assertEquals(2, memories.count(),
                "D-2009 §3: an invalidated row releases the dedupe key, so a later write is a new row");
        assertFalse(second.getId().equals(first.getId()),
                "the failed row must not be resurrected or rewritten");
        assertEquals(1, memoryRefs.countByMemoryId(first.getId()),
                "the invalidated row keeps its original provenance, untouched");
        assertEquals(1, memoryRefs.countByMemoryId(second.getId()));
        assertEquals(AgentMemory.STATE_ACTIVE, second.getLifecycleState());
        assertEquals(AgentMemory.ORIGIN_UI, second.getOrigin());
        assertEquals("user-2", second.getSourceRef());

        AgentMemory superseded = memoryService.remember(
                write("Superseded row", AgentMemory.ORIGIN_UI, "user-3", false));
        jdbcTemplate.update("UPDATE memories SET lifecycle_state = 'superseded' WHERE id = CAST(? AS UUID)",
                superseded.getId().toString());
        AgentMemory replacement = memoryService.remember(
                write("Superseded row", AgentMemory.ORIGIN_UI, "user-4", false));
        assertEquals(4, memories.count(), "superseded releases the key on the same terms as invalidated");
        assertFalse(replacement.getId().equals(superseded.getId()));
        assertEquals("user-4", replacement.getSourceRef());
    }

    @Test
    void anEditMayTakeContentWhoseOnlyOtherRowIsInvalidated() {
        fixture();
        AgentMemory failed = memoryService.remember(
                write("formerly occupied sentence", AgentMemory.ORIGIN_UI, "user-1", false));
        jdbcTemplate.update("UPDATE memories SET lifecycle_state = 'invalidated' WHERE id = CAST(? AS UUID)",
                failed.getId().toString());
        AgentMemory target = memoryService.remember(
                write("current sentence", AgentMemory.ORIGIN_UI, "user-2", false));

        AgentMemory edited = memoryService.update(new AgentMemoryService.MemoryUpdate(
                principalId, workspaceId, target.getId(), "formerly occupied sentence", null,
                userId.toString()));
        assertEquals("formerly occupied sentence", edited.getContent());
        assertEquals(AgentMemoryNormalizer.sha256Hex(edited.getContent()), edited.getContentSha256());
        assertEquals(2, memories.count(), "the invalidated row is untouched; the edit moves the live row");
        assertEquals(AgentMemory.STATE_INVALIDATED,
                memories.findById(failed.getId()).orElseThrow().getLifecycleState());
    }

    @Test
    void userAndAgentUserWritesRequireTheirExactOwnerTupleAndUseTheirOwnKeys() {
        fixture();
        AgentMemory userRow = memoryService.remember(agentUserWrite(
                AgentMemoryService.MemoryOwner.user(userId), "Shared sentence"));
        AgentMemory agentRow = memoryService.remember(
                write("Shared sentence", AgentMemory.ORIGIN_UI, "user-1", false));
        AgentMemory agentUserRow = memoryService.remember(agentUserWrite(
                AgentMemoryService.MemoryOwner.agentUser(principalId, userId), "Shared sentence"));

        assertEquals(3, memories.count(),
                "the same sentence in three owner shapes is three rows, not one shared key");
        assertEquals(AgentMemory.OWNER_KIND_USER, userRow.getOwnerKind());
        assertEquals(userId, userRow.getUserId());
        assertNull(userRow.getPrincipalId(), "the user shape must not carry a principal");
        assertNull(userRow.getSubjectUserId(), "the user shape must not carry a subject");
        assertEquals(AgentMemory.OWNER_KIND_AGENT, agentRow.getOwnerKind());
        assertNull(agentRow.getUserId(), "the agent shape must not carry a user");
        assertEquals(principalId, agentRow.getPrincipalId());
        assertEquals(AgentMemory.OWNER_KIND_AGENT_USER, agentUserRow.getOwnerKind());
        assertNull(agentUserRow.getUserId());
        assertEquals(principalId, agentUserRow.getPrincipalId());
        assertEquals(userId, agentUserRow.getSubjectUserId());

        assertThrows(CpApiException.class, () -> memoryService.remember(
                new AgentMemoryService.MemoryWrite(
                        new AgentMemoryService.MemoryOwner(AgentMemory.OWNER_KIND_AGENT_USER, null,
                                principalId, null), workspaceId, "x", AgentMemory.ORIGIN_UI,
                        "user-1", false, userId.toString(), List.of())));
    }

    // ---------------------------------------------------------------------------------------
    // fixtures / helpers
    // ---------------------------------------------------------------------------------------

    private AgentMemoryService.PassiveWrite passive(String content, String origin,
                                                    String sourceRef) {
        return passive(content, origin, sourceRef, List.of());
    }

    private AgentMemoryService.PassiveWrite passive(String content, String origin,
                                                    String sourceRef,
                                                    List<MemoryWriteService.Ref> refs) {
        return new AgentMemoryService.PassiveWrite(
                new AgentMemoryService.MemoryOwner(AgentMemory.OWNER_KIND_AGENT, null, principalId,
                        null), workspaceId, content, origin, sourceRef, userId.toString(), refs);
    }

    private AgentMemoryService.MemoryWrite write(String content, String origin,
                                                 String sourceRef, boolean pinned) {
        return write(content, origin, sourceRef, pinned, List.of());
    }

    private AgentMemoryService.MemoryWrite write(String content, String origin,
                                                 String sourceRef, boolean pinned,
                                                 List<MemoryWriteService.Ref> refs) {
        return new AgentMemoryService.MemoryWrite(
                new AgentMemoryService.MemoryOwner(AgentMemory.OWNER_KIND_AGENT, null, principalId,
                        null), workspaceId, content, origin, sourceRef, pinned, userId.toString(),
                refs);
    }

    private AgentMemoryService.MemoryWrite agentUserWrite(
            AgentMemoryService.MemoryOwner owner, String content) {
        return new AgentMemoryService.MemoryWrite(owner, workspaceId, content, AgentMemory.ORIGIN_UI,
                "user-1", false, userId.toString(), List.of());
    }

    private static MemoryWriteService.Ref ref(String kind, String refId) {
        return MemoryWriteService.Ref.of(kind, refId, null, null, null);
    }

    private void fixture() {
        User user = userRepository.saveAndFlush(new User(
                "memory-service-" + UUID.randomUUID() + "@test.com", "hash", "Memory service owner"));
        userId = user.getId();
        principalId = savePrincipal("Memory owner principal", userId);
        workspaceId = workspaceFixture.createOwnedWorkspace("Memory service ws", userId.toString()).getId();
        otherWorkspaceId = workspaceFixture.createOwnedWorkspace("Memory other ws", userId.toString()).getId();
    }

    private UUID savePrincipal(String name, UUID owner) {
        AgentPrincipal principal = TestAgentPrincipals.newUserAgentPrincipal(owner);
        principal.setName(name);
        principal.setCreatedByUserId(owner.toString());
        principal.setTemplateSnapshot(objectMapper.createObjectNode());
        return principalRepository.saveAndFlush(principal).getId();
    }

    private int auditCount(String action) {
        return jdbcTemplate.queryForObject(
                "SELECT count(*) FROM audit_logs WHERE action = ?", Integer.class, action);
    }
}
