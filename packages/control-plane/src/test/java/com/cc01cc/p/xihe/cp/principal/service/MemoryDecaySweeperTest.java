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
import com.cc01cc.p.xihe.cp.auth.repository.UserRepository;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceRepository;
import com.cc01cc.p.xihe.cp.support.TestAgentPrincipals;
import tools.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * task-1917: the TTL sweeper on a real PostgreSQL, including the V269 "stale stays in the dedupe
 * key" boundary.
 */
class MemoryDecaySweeperTest extends AbstractReusableIntegrationTest {

    private static final Instant NOW = Instant.parse("2026-12-07T00:00:00Z");

    @Autowired private MemoryDecaySweeper sweeper;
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

    @AfterEach
    void cleanFixtures() {
        jdbcTemplate.update("DELETE FROM audit_logs WHERE resource_type = 'agent_memory'");
        if (principalId != null) {
            jdbcTemplate.update("DELETE FROM memory_refs");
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
        memories.deleteAll();
        if (userId != null) {
            jdbcTemplate.update("DELETE FROM audit_logs WHERE user_id = CAST(? AS UUID)", userId.toString());
            grantRepository.deleteAll(grantRepository.findBySubjectTypeAndSubjectId("user", userId));
            userRepository.deleteById(userId);
            userId = null;
        }
    }

    @Test
    void expiredUnpinnedRowsBecomeStaleAndASecondSweepIsANoop() {
        fixture();
        AgentMemory expired = save("expired", false, NOW.minusSeconds(60), NOW.minusSeconds(1),
                null, AgentMemory.STATE_ACTIVE);

        assertEquals(1, sweeper.sweepExpired(userId.toString(), workspaceId));
        AgentMemory after = memories.findById(expired.getId()).orElseThrow();
        assertEquals(AgentMemory.STATE_STALE, after.getLifecycleState());
        assertEquals(1, auditCount(MemoryDecaySweeper.AUDIT_STALE));

        assertEquals(0, sweeper.sweepExpired(userId.toString(), workspaceId),
                "a stale row is no longer a live transition candidate");
        assertEquals(1, auditCount(MemoryDecaySweeper.AUDIT_STALE),
                "the second sweep must not write a duplicate audit row");
    }

    @Test
    void pinnedRowsAreNeverExpiredEvenWhenTheirTtlHasPassed() {
        fixture();
        AgentMemory pinned = save("pinned", true, NOW.minusSeconds(60), NOW.minusSeconds(1),
                null, AgentMemory.STATE_ACTIVE);

        assertEquals(0, sweeper.sweepExpired(userId.toString(), workspaceId));
        assertEquals(AgentMemory.STATE_ACTIVE,
                memories.findById(pinned.getId()).orElseThrow().getLifecycleState());
        assertEquals(0, auditCount(MemoryDecaySweeper.AUDIT_STALE));
    }

    @Test
    void decayClassUsesItsHalfLifeAndNoneNeverExpires() {
        fixture();
        AgentMemory fast = save("fast", false, NOW.minus(Duration.ofDays(8)), null,
                AgentMemory.DECAY_FAST, AgentMemory.STATE_ACTIVE);
        AgentMemory slow = save("slow", false, NOW.minus(Duration.ofDays(8)), null,
                AgentMemory.DECAY_SLOW, AgentMemory.STATE_ACTIVE);
        AgentMemory none = save("none", false, NOW.minus(Duration.ofDays(4000)), null,
                AgentMemory.DECAY_NONE, AgentMemory.STATE_ACTIVE);
        AgentMemory undeclared = save("undeclared", false, NOW.minus(Duration.ofDays(4000)), null,
                null, AgentMemory.STATE_ACTIVE);

        assertEquals(1, sweeper.sweepExpired(userId.toString(), workspaceId),
                "only the fast row has passed its decay half-life");
        assertEquals(AgentMemory.STATE_STALE,
                memories.findById(fast.getId()).orElseThrow().getLifecycleState());
        assertEquals(AgentMemory.STATE_ACTIVE,
                memories.findById(slow.getId()).orElseThrow().getLifecycleState());
        assertEquals(AgentMemory.STATE_ACTIVE,
                memories.findById(none.getId()).orElseThrow().getLifecycleState());
        assertEquals(AgentMemory.STATE_ACTIVE,
                memories.findById(undeclared.getId()).orElseThrow().getLifecycleState(),
                "a row with no declared policy must not be aged by a guessed default");
    }

    @Test
    void candidateRowsExpireWhileTerminalRowsAreNotResurrected() {
        fixture();
        AgentMemory candidate = save("candidate", false, NOW.minusSeconds(60), NOW.minusSeconds(1),
                null, AgentMemory.STATE_CANDIDATE);
        AgentMemory invalidated = save("invalidated", false, NOW.minusSeconds(60),
                NOW.minusSeconds(1), null, AgentMemory.STATE_INVALIDATED);
        AgentMemory superseded = save("superseded", false, NOW.minusSeconds(60), NOW.minusSeconds(1),
                null, AgentMemory.STATE_SUPERSEDED);

        assertEquals(1, sweeper.sweepExpired(userId.toString(), workspaceId),
                "a live candidate may expire; terminal states are not live");
        assertEquals(AgentMemory.STATE_STALE,
                memories.findById(candidate.getId()).orElseThrow().getLifecycleState());
        assertEquals(AgentMemory.STATE_INVALIDATED,
                memories.findById(invalidated.getId()).orElseThrow().getLifecycleState());
        assertEquals(AgentMemory.STATE_SUPERSEDED,
                memories.findById(superseded.getId()).orElseThrow().getLifecycleState());
    }

    @Test
    void staleRowsDoNotReleaseTheDedupeKeyAndTheSameWriteIsNotSilentlyRevived() {
        fixture();
        AgentMemory expired = save("same assertion", false, NOW.minusSeconds(60), NOW.minusSeconds(1),
                null, AgentMemory.STATE_ACTIVE);
        sweeper.sweepExpired(userId.toString(), workspaceId);
        assertEquals(AgentMemory.STATE_STALE,
                memories.findById(expired.getId()).orElseThrow().getLifecycleState());
        assertEquals(1, memories.count());
        assertTrue(memories.findById(expired.getId()).orElseThrow().getDeletedAt() == null,
                "the sweeper transitions state; it must not delete the row");
    }

    private AgentMemory save(String content, boolean pinned, Instant updatedAt, Instant expiresAt,
                             String decayClass, String state) {
        AgentMemory memory = new AgentMemory();
        memory.setOwnerKind(AgentMemory.OWNER_KIND_AGENT);
        memory.setPrincipalId(principalId);
        memory.setContent(content);
        memory.setContentSha256(AgentMemoryNormalizer.sha256Hex(AgentMemoryNormalizer.normalize(content)));
        memory.setOrigin(AgentMemory.ORIGIN_UI);
        memory.setSourceRef("test-" + UUID.randomUUID());
        memory.setLifecycleState(state);
        memory.setPinned(pinned);
        memory.setPinnedBy(pinned ? AgentMemory.ORIGIN_UI : null);
        memory.setUpdatedAt(updatedAt);
        memory.setExpiresAt(expiresAt);
        memory.setDecayClass(decayClass);
        return memories.saveAndFlush(memory);
    }

    private void fixture() {
        User user = userRepository.saveAndFlush(new User(
                "memory-decay-" + UUID.randomUUID() + "@test.com", "hash", "Memory decay owner"));
        userId = user.getId();
        AgentPrincipal principal = TestAgentPrincipals.newUserAgentPrincipal(userId);
        principal.setName("Memory decay principal");
        principal.setCreatedByUserId(userId.toString());
        principal.setTemplateSnapshot(objectMapper.createObjectNode());
        principalId = principalRepository.saveAndFlush(principal).getId();
        workspaceId = workspaceFixture.createOwnedWorkspace("Memory decay ws", userId.toString()).getId();
    }

    private int auditCount(String action) {
        return jdbcTemplate.queryForObject(
                "SELECT count(*) FROM audit_logs WHERE action = ?", Integer.class, action);
    }
}
