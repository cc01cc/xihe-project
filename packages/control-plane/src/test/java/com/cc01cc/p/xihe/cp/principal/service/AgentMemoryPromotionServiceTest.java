package com.cc01cc.p.xihe.cp.principal.service;


import com.cc01cc.p.xihe.cp.AbstractReusableIntegrationTest;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.AgentMemoryPromotionProperties;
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
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * task-1927: the three legal promotion paths, the rejection/merge transitions, and the "no
 * automatic promotion by confidence alone" rule.
 */
class AgentMemoryPromotionServiceTest extends AbstractReusableIntegrationTest {

    @Autowired private AgentMemoryPromotionService promotion;
    @Autowired private AgentMemoryService memoryService;
    @Autowired private AgentMemoryRepository memories;
    @Autowired private MemoryRefRepository memoryRefs;
    @Autowired private AgentPrincipalRepository principalRepository;
    @Autowired private UserRepository userRepository;
    @Autowired private AuthorizationGrantRepository grantRepository;
    @Autowired private WorkspaceFixture workspaceFixture;
    @Autowired private JdbcTemplate jdbcTemplate;
    @Autowired private AgentMemoryPromotionProperties properties;

    private UUID userId;
    private UUID principalId;
    private UUID workspaceId;

    @AfterEach
    void cleanFixtures() {
        jdbcTemplate.update("DELETE FROM audit_logs WHERE resource_type = 'agent_memory'");
        jdbcTemplate.update("DELETE FROM memory_refs");
        memories.deleteAll();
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
        properties.setLowRiskEnabled(false);
    }

    @Test
    void userConfirmationPromotesCandidate() {
        fixture();
        AgentMemory candidate = candidate("confirmed assertion");

        AgentMemory promoted = promotion.confirm(
                new AgentMemoryPromotionService.Review(candidate.getId(), null, userId.toString(), "ok"),
                owner(), workspaceId, userId.toString());

        assertEquals(AgentMemory.STATE_ACTIVE, promoted.getLifecycleState());
        assertEquals(1, auditCount(AgentMemoryService.AUDIT_PROMOTED));
    }

    @Test
    void confirmationCanEditTheContentBeforePromotion() {
        fixture();
        AgentMemory candidate = candidate("original text");

        AgentMemory promoted = promotion.confirm(
                new AgentMemoryPromotionService.Review(candidate.getId(), "edited text", userId.toString(),
                        "edited by reviewer"), owner(), workspaceId, userId.toString());

        assertEquals("edited text", promoted.getContent());
        assertNotEquals(AgentMemoryNormalizer.sha256Hex("original text"),
                promoted.getContentSha256());
        assertEquals(AgentMemory.STATE_ACTIVE, promoted.getLifecycleState());
    }

    @Test
    void rejectionInvalidatesWithReasonAndNeverDeletes() {
        fixture();
        AgentMemory candidate = candidate("rejected assertion");

        AgentMemory rejected = promotion.reject(
                new AgentMemoryPromotionService.Review(candidate.getId(), null, userId.toString(),
                        "not a stable fact"), owner(), workspaceId, userId.toString());

        assertEquals(AgentMemory.STATE_INVALIDATED, rejected.getLifecycleState());
        assertNull(rejected.getDeletedAt());
        assertEquals(AgentMemory.STATE_INVALIDATED,
                memories.findById(candidate.getId()).orElseThrow().getLifecycleState());
        assertEquals(1, auditCount(AgentMemoryPromotionService.AUDIT_REJECTED));
        assertTrue(jdbcTemplate.queryForList(
                "SELECT details FROM audit_logs WHERE resource_type = 'agent_memory' "
                        + "AND action = 'memory_rejected'", String.class).getFirst()
                .contains("not a stable fact"));
    }

    @Test
    void anAdminCanApproveABatch() {
        fixture();
        AgentMemory first = candidate("batch one");
        AgentMemory second = candidate("batch two");

        List<AgentMemory> promoted = promotion.approve(
                new AgentMemoryPromotionService.BatchApproval(List.of(first.getId(), second.getId()),
                        "admin", "batch reviewed"), owner(), workspaceId, userId.toString());

        assertEquals(2, promoted.size());
        assertTrue(promoted.stream()
                .allMatch(row -> AgentMemory.STATE_ACTIVE.equals(row.getLifecycleState())));
    }

    @Test
    void noAutomaticPromotionByConfidenceAlone() {
        fixture();
        AgentMemory candidate = candidate("high confidence but no rule enabled");
        candidate.setConfidence(0.99f);
        candidate = memories.saveAndFlush(candidate);

        List<AgentMemory> promoted = promotion.promoteLowRisk(List.of(candidate.getId()), owner(),
                workspaceId, userId.toString());

        assertTrue(promoted.isEmpty());
        assertEquals(AgentMemory.STATE_CANDIDATE,
                memories.findById(candidate.getId()).orElseThrow().getLifecycleState());
    }

    @Test
    void theLowRiskRuleIsThresholdAndConfigDriven() {
        fixture();
        properties.setLowRiskEnabled(true);
        properties.setMinimumConfidence(0.9f);
        AgentMemory below = candidate("below threshold");
        below.setConfidence(0.5f);
        below = memories.saveAndFlush(below);
        AgentMemory above = candidate("above threshold");
        above.setConfidence(0.95f);
        above = memories.saveAndFlush(above);
        refsOf(above);

        List<AgentMemory> promoted = promotion.promoteLowRisk(
                List.of(below.getId(), above.getId()), owner(), workspaceId, userId.toString());

        assertEquals(1, promoted.size());
        assertEquals(above.getId(), promoted.getFirst().getId());
        assertEquals(AgentMemory.STATE_CANDIDATE,
                memories.findById(below.getId()).orElseThrow().getLifecycleState());
        assertEquals(1, auditCount(AgentMemoryPromotionService.AUDIT_LOW_RISK));
    }

    @Test
    void sensitiveKindsAreNeverAutoPromoted() {
        fixture();
        properties.setLowRiskEnabled(true);
        properties.setMinimumConfidence(0.1f);
        AgentMemory sensitive = candidate("credential-like assertion");
        sensitive.setConfidence(0.99f);
        sensitive.setMemoryKind(AgentMemory.MEMORY_KIND_CREDENTIAL);
        sensitive = memories.saveAndFlush(sensitive);
        refsOf(sensitive);

        assertTrue(promotion.promoteLowRisk(List.of(sensitive.getId()), owner(), workspaceId,
                userId.toString()).isEmpty());
    }

    @Test
    void aMergeSupersedesTheLoserAndKeepsBothRows() {
        fixture();
        AgentMemory survivor = candidate("survivor assertion");
        AgentMemory merged = candidate("merged assertion");

        AgentMemory result = promotion.merge(owner(), survivor.getId(), merged.getId(), workspaceId,
                userId.toString(), "duplicate");

        assertEquals(survivor.getId(), result.getId());
        assertEquals(AgentMemory.STATE_CANDIDATE, result.getLifecycleState());
        AgentMemory loser = memories.findById(merged.getId()).orElseThrow();
        assertEquals(AgentMemory.STATE_SUPERSEDED, loser.getLifecycleState());
        assertEquals(survivor.getId(), loser.getSupersedesMemoryId());
        assertEquals(2, memories.count());
        assertEquals(1, auditCount(AgentMemoryPromotionService.AUDIT_MERGED));
    }

    @Test
    void aForeignCandidateIsIndistinguishableFromAMissingOne() {
        fixture();
        AgentMemory candidate = candidate("only this owner can decide");
        AgentMemoryService.MemoryOwner other = AgentMemoryService.MemoryOwner.agent(
                UUID.fromString("00000000-0000-4000-8000-000000000192"));

        CpApiException decision = assertThrows(CpApiException.class, () -> promotion.confirm(
                new AgentMemoryPromotionService.Review(candidate.getId(), null, userId.toString(), "ok"),
                other, workspaceId, userId.toString()));

        assertEquals(HttpStatus.NOT_FOUND, decision.getStatus());
        assertEquals("MEMORY_NOT_FOUND", decision.getCode());
        assertEquals(AgentMemory.STATE_CANDIDATE,
                memories.findById(candidate.getId()).orElseThrow().getLifecycleState());
    }

    // ---------------------------------------------------------------------------------------
    // fixtures
    // ---------------------------------------------------------------------------------------

    private AgentMemoryService.MemoryOwner owner() {
        return AgentMemoryService.MemoryOwner.agent(principalId);
    }

    private AgentMemory candidate(String content) {
        AgentMemory memory = new AgentMemory();
        memory.setOwnerKind(AgentMemory.OWNER_KIND_AGENT);
        memory.setPrincipalId(principalId);
        memory.setContent(content);
        memory.setContentSha256(AgentMemoryNormalizer.sha256Hex(content));
        memory.setOrigin(AgentMemory.ORIGIN_PASSIVE_SUMMARY);
        memory.setSourceRef("passive.summary:" + UUID.randomUUID() + ":1");
        memory.setLifecycleState(AgentMemory.STATE_CANDIDATE);
        memory.setConfidence(0.5f);
        return memories.saveAndFlush(memory);
    }

    private void refsOf(AgentMemory memory) {
        MemoryRef ref = new MemoryRef();
        ref.setMemoryId(memory.getId());
        ref.setRefKind(MemoryRef.REF_KIND_SESSION);
        ref.setRefId("session-1927");
        memoryRefs.saveAndFlush(ref);
    }

    private long auditCount(String action) {
        return jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM audit_logs WHERE resource_type = 'agent_memory' "
                        + "AND action = ?", Long.class, action);
    }

    private void fixture() {
        User user = userRepository.saveAndFlush(new User(
                "memory-promotion-" + UUID.randomUUID() + "@test.com", "hash",
                "Memory promotion owner"));
        userId = user.getId();
        AgentPrincipal principal = TestAgentPrincipals.newUserAgentPrincipal(userId);
        principal.setName("Memory promotion principal");
        principal.setCreatedByUserId(userId.toString());
        principalId = principalRepository.saveAndFlush(principal).getId();
        workspaceId = workspaceFixture.createOwnedWorkspace("Memory promotion ws", userId.toString())
                .getId();
    }
}
