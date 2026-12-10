package com.cc01cc.p.xihe.cp.principal.service;


import com.cc01cc.p.xihe.cp.AbstractReusableIntegrationTest;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.principal.entity.AgentMemory;
import com.cc01cc.p.xihe.cp.principal.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.principal.entity.MemoryRef;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.integration.WorkspaceFixture;
import com.cc01cc.p.xihe.cp.principal.repository.AgentMemoryRepository;
import com.cc01cc.p.xihe.cp.principal.repository.AgentPrincipalRepository;
import com.cc01cc.p.xihe.cp.policy.repository.AuthorizationGrantRepository;
import com.cc01cc.p.xihe.cp.principal.repository.MemoryRefRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionRepository;
import com.cc01cc.p.xihe.cp.auth.repository.UserRepository;
import com.cc01cc.p.xihe.cp.support.TestAgentPrincipals;
import com.cc01cc.p.xihe.cp.support.TestWorkspaceCleanup;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * task-1927: extraction is candidate-only, provenance-bound and partition-bound.
 *
 * <p>These assertions run against a migrated PostgreSQL so the V269 passive-origin CHECK is part of
 * the evidence, not a mock's opinion. The decision matrix itself (cross-user refusal, dry-run, batch
 * idempotency) is exercised through the same service entry the product path uses.</p>
 */
class AgentMemoryExtractionServiceTest extends AbstractReusableIntegrationTest {

    @Autowired private AgentMemoryExtractionService extraction;
    @Autowired private AgentMemoryRepository memories;
    @Autowired private MemoryRefRepository memoryRefs;
    @Autowired private AgentPrincipalRepository principalRepository;
    @Autowired private UserRepository userRepository;
    @Autowired private SessionRepository sessions;
    @Autowired private AuthorizationGrantRepository grantRepository;
    @Autowired private WorkspaceFixture workspaceFixture;
    @Autowired private JdbcTemplate jdbcTemplate;

    private UUID userId;
    private UUID principalId;
    private UUID workspaceId;
    private UUID sessionId;

    @AfterEach
    void cleanFixtures() {
        jdbcTemplate.update("DELETE FROM audit_logs WHERE resource_type = 'agent_memory'");
        jdbcTemplate.update("DELETE FROM memory_refs");
        memories.deleteAll();
        if (sessionId != null) {
            sessions.deleteById(sessionId);
        }
        if (principalId != null) {
            grantRepository.deleteAll(
                    grantRepository.findBySubjectTypeAndSubjectId("agent_principal", principalId));
            principalRepository.deleteById(principalId);
        }
        if (workspaceId != null) {
            workspaceFixture.unbindWorkspace(workspaceId);
            TestWorkspaceCleanup.deleteWorkspace(jdbcTemplate, workspaceId);
        }
        if (userId != null) {
            jdbcTemplate.update("DELETE FROM audit_logs WHERE user_id = CAST(? AS UUID)",
                    userId.toString());
            grantRepository.deleteAll(grantRepository.findBySubjectTypeAndSubjectId("user", userId));
            userRepository.deleteById(userId);
        }
        userId = null;
        principalId = null;
        workspaceId = null;
        sessionId = null;
    }

    @Test
    void extractionNeverWritesActiveForAnySource() {
        fixture();

        AgentMemory tool = extraction.extract(toolRequest("scope: deploy window is 09:00 UTC"))
                .memory();
        AgentMemory summary = extraction.extract(summaryRequest("deploy window is 09:00 UTC",
                1L)).memory();
        AgentMemory judge = extraction.extract(judgeRequest("release notes ship on Friday", 2L))
                .memory();

        assertEquals(AgentMemory.STATE_CANDIDATE, tool.getLifecycleState());
        assertEquals(AgentMemory.STATE_CANDIDATE, summary.getLifecycleState());
        assertEquals(AgentMemory.STATE_CANDIDATE, judge.getLifecycleState());
        assertTrue(memories.findAll().stream()
                .allMatch(row -> AgentMemory.STATE_CANDIDATE.equals(row.getLifecycleState())),
                "extraction must never produce an injectable row");
        assertTrue(extractionPlan(tool).dedupeHit(), "the tool row is already present");
    }

    @Test
    void everyCandidateCarriesRefsAndConcidenceAndTheOwnerPartition() {
        fixture();
        AgentMemoryExtractionService.ExtractionResult result = extraction.extract(
                summaryRequest("deployment happens on Friday", 1L));

        AgentMemory row = result.memory();
        assertEquals(AgentMemory.OWNER_KIND_AGENT, row.getOwnerKind());
        assertEquals(principalId, row.getPrincipalId());
        assertEquals(AgentMemory.ORIGIN_PASSIVE_SUMMARY, row.getOrigin());
        assertNotNull(row.getConfidence());
        assertEquals(1, memoryRefs.countByMemoryId(row.getId()),
                "a candidate without a ref would be unauditable provenance");
        assertEquals(AgentMemory.STATE_CANDIDATE, row.getLifecycleState());
    }

    @Test
    void aCandidateWithoutRefsIsRejectedBeforeAnyWrite() {
        fixture();
        AgentMemoryExtractionService.Candidate bare = new AgentMemoryExtractionService.Candidate(
                "bare assertion", 0.9f, "extract.tool:run-1", null, null, List.of(), null, false);

        CpApiException rejected = assertThrows(CpApiException.class, () -> extraction.extract(
                new AgentMemoryExtractionService.ExtractionRequest(AgentMemoryExtractionService.Source.TOOL,
                        AgentMemoryService.MemoryOwner.agent(principalId), workspaceId,
                        sessionId.toString(), null, 0L, bare, userId.toString())));

        assertEquals(HttpStatus.BAD_REQUEST, rejected.getStatus());
        assertEquals(0, memories.count());
    }

    @Test
    void extractionRejectsCrossUserSubject() {
        fixture();
        User other = userRepository.saveAndFlush(new User(
                "memory-other-" + UUID.randomUUID() + "@test.com", "hash", "Other user"));
        try {
            AgentMemoryExtractionService.ExtractionRequest cross = new AgentMemoryExtractionService.ExtractionRequest(
                    AgentMemoryExtractionService.Source.SUMMARY,
                    AgentMemoryService.MemoryOwner.agentUser(principalId, other.getId()),
                    workspaceId, sessionId.toString(), null, 0L,
                    AgentMemoryExtractionService.Candidate.passive(AgentMemoryExtractionService.Source.SUMMARY,
                            "cross-user assertion", workspaceId, sessionId.toString(), 0L, 0.9f,
                            null, null), userId.toString());

            CpApiException rejected = assertThrows(CpApiException.class,
                    () -> extraction.extract(cross));

            assertEquals(HttpStatus.FORBIDDEN, rejected.getStatus());
            assertEquals("MEMORY_CROSS_USER_EXTRACTION", rejected.getCode());
            assertEquals(0, memories.count());
        } finally {
            jdbcTemplate.update("DELETE FROM audit_logs WHERE user_id = CAST(? AS UUID)",
                    other.getId().toString());
            userRepository.deleteById(other.getId());
        }
    }

    @Test
    void repeatedExtractionIsIdempotent() {
        fixture();
        AgentMemoryExtractionService.ExtractionResult first = extraction.extract(
                summaryRequest("stable fact from summary", 7L));
        AgentMemoryExtractionService.ExtractionResult second = extraction.extract(
                summaryRequest("stable fact from summary", 7L));

        assertEquals(first.memory().getId(), second.memory().getId());
        assertEquals(1, memories.count(), "the passive natural key makes a replay a dedupe hit");
        assertEquals(1, memoryRefs.countByMemoryId(first.memory().getId()));
    }

    @Test
    void aDryRunPlansWithoutWriting() {
        fixture();
        AgentMemoryExtractionService.ExtractionPlan plan = extraction.plan(summaryRequest(
                "plan-only assertion", 3L));

        assertEquals("summary", plan.source());
        assertEquals("passive.summary:" + sessionId + ":3", plan.sourceRef());
        assertTrue(!plan.dedupeHit());
        assertEquals(0, memories.count(), "a dry run must not create a row");
    }

    @Test
    void theToolSourceStillLandsThroughTheSingleWriteSeam() {
        fixture();
        AgentMemoryExtractionService.ExtractionResult result = extraction.extract(
                toolRequest("scope: the release tag is v1.9"));
        assertEquals(1, memories.count());
        assertEquals(AgentMemory.ORIGIN_TOOL, result.memory().getOrigin());
        assertEquals(AgentMemory.STATE_CANDIDATE, result.memory().getLifecycleState());
    }

    // ---------------------------------------------------------------------------------------
    // fixtures
    // ---------------------------------------------------------------------------------------

    private AgentMemoryExtractionService.ExtractionRequest toolRequest(String content) {
        return new AgentMemoryExtractionService.ExtractionRequest(AgentMemoryExtractionService.Source.TOOL,
                AgentMemoryService.MemoryOwner.agent(principalId), workspaceId, sessionId.toString(),
                "run-1927", 0L,
                AgentMemoryExtractionService.Candidate.tool(content, workspaceId, principalId,
                        sessionId.toString(), "run-1927", 0.9f, "line 4", null, "release-scope",
                        false), userId.toString());
    }

    private AgentMemoryExtractionService.ExtractionRequest summaryRequest(String content, long cursor) {
        return new AgentMemoryExtractionService.ExtractionRequest(AgentMemoryExtractionService.Source.SUMMARY,
                AgentMemoryService.MemoryOwner.agent(principalId), workspaceId, sessionId.toString(),
                null, cursor,
                AgentMemoryExtractionService.Candidate.passive(AgentMemoryExtractionService.Source.SUMMARY,
                        content, workspaceId, sessionId.toString(), cursor, 0.8f, "summary line",
                        null), userId.toString());
    }

    private AgentMemoryExtractionService.ExtractionRequest judgeRequest(String content, long cursor) {
        return new AgentMemoryExtractionService.ExtractionRequest(AgentMemoryExtractionService.Source.JUDGE,
                AgentMemoryService.MemoryOwner.agent(principalId), workspaceId, sessionId.toString(),
                null, cursor,
                AgentMemoryExtractionService.Candidate.passive(AgentMemoryExtractionService.Source.JUDGE,
                        content, workspaceId, sessionId.toString(), cursor, 0.75f, "judge line",
                        null), userId.toString());
    }

    private AgentMemoryExtractionService.ExtractionPlan extractionPlan(AgentMemory memory) {
        return extraction.plan(new AgentMemoryExtractionService.ExtractionRequest(
                AgentMemoryExtractionService.Source.TOOL,
                AgentMemoryService.MemoryOwner.agent(principalId), workspaceId, sessionId.toString(),
                "run-1927", 0L,
                new AgentMemoryExtractionService.Candidate(memory.getContent(), 0.9f,
                        "extract.tool:run-1927", "line 4", null,
                        List.of(new MemoryWriteService.Ref(MemoryRef.REF_KIND_RUN, "run-1927",
                                workspaceId, sessionId, null, "line 4", null)), "release-scope", false),
                userId.toString()));
    }

    private void fixture() {
        User user = userRepository.saveAndFlush(new User(
                "memory-extract-" + UUID.randomUUID() + "@test.com", "hash", "Memory extract owner"));
        userId = user.getId();
        AgentPrincipal principal = TestAgentPrincipals.newUserAgentPrincipal(userId);
        principal.setName("Memory extract principal");
        principal.setCreatedByUserId(userId.toString());
        principalId = principalRepository.saveAndFlush(principal).getId();
        workspaceId = workspaceFixture.createOwnedWorkspace("Memory extract ws", userId.toString())
                .getId();
        Session session = new Session(workspaceId.toString(), userId.toString(), "Memory extraction");
        session.setId(UUID.randomUUID());
        sessions.saveAndFlush(session);
        sessionId = session.getId();
        bindPrimaryParticipant(session.getId().toString(), principalId.toString());
    }
}
