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
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * task-1917 / V281: same-slot supersede and conflict on a real PostgreSQL.
 *
 * <p>A slot is one semantic position in one owner tuple. UPDATE supersedes the old row and points
 * the new one at it; CONFLICT keeps both active in one group; a different owner's same slot is not
 * touched; NULL slot keeps the pre-1917 content-only behaviour.</p>
 */
class MemorySlotSupersedeTest extends AbstractReusableIntegrationTest {

    @Autowired private AgentMemoryService memoryService;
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
    private UUID otherPrincipalId;

    @AfterEach
    void cleanFixtures() {
        jdbcTemplate.update("DELETE FROM audit_logs WHERE resource_type = 'agent_memory'");
        jdbcTemplate.update("DELETE FROM memory_refs");
        memories.deleteAll();
        for (UUID principal : new UUID[] {principalId, otherPrincipalId}) {
            if (principal != null) {
                grantRepository.deleteAll(
                        grantRepository.findBySubjectTypeAndSubjectId("agent_principal", principal));
                principalRepository.deleteById(principal);
            }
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
        principalId = null;
        otherPrincipalId = null;
        workspaceId = null;
        userId = null;
    }

    @Test
    void aSameSlotUpdateSupersedesTheOldRowAndLinksTheNewOne() {
        fixture();
        AgentMemory prior = memoryService.remember(write(principalId,
                "The deploy window is 09:00 UTC.", "deploy-window", false));
        AgentMemory next = memoryService.remember(write(principalId,
                "The deploy window is 10:30 UTC.", "deploy-window", false));

        AgentMemory oldRow = memories.findById(prior.getId()).orElseThrow();
        assertEquals(AgentMemory.STATE_SUPERSEDED, oldRow.getLifecycleState());
        assertNull(oldRow.getDeletedAt(), "supersede is a state transition, never a delete");
        assertEquals(prior.getId(), next.getSupersedesMemoryId());
        assertEquals(AgentMemory.STATE_ACTIVE, next.getLifecycleState());
        assertEquals("deploy-window", next.getSlotKey());
        assertEquals(List.of(next.getId()),
                memoryService.activeMemories(principalId).stream()
                        .map(AgentMemory::getId).toList(),
                "injection must see only the new slot value");
        assertEquals(2, memories.count(), "both rows stay durable");
    }

    @Test
    void aConflictKeepsBothRowsActiveInOneGroup() {
        fixture();
        AgentMemory first = memoryService.remember(write(principalId,
                "The deploy window is 09:00 UTC.", "deploy-window", false));
        AgentMemory second = memoryService.remember(write(principalId,
                "The deploy window is 10:30 UTC.", "deploy-window", true));

        assertEquals(AgentMemory.STATE_ACTIVE,
                memories.findById(first.getId()).orElseThrow().getLifecycleState());
        assertEquals(AgentMemory.STATE_ACTIVE, second.getLifecycleState());
        assertNotNull(second.getConflictGroupId());
        assertEquals(second.getConflictGroupId(),
                memories.findById(first.getId()).orElseThrow().getConflictGroupId());
        assertEquals(2, memoryService.activeMemories(principalId).size(),
                "a conflict keeps both facts injectable");
    }

    @Test
    void aConflictOnAFeaturedSlotDoesNotTripTheOneLiveRowIndex() {
        fixture();
        AgentMemory first = memoryService.remember(write(principalId,
                "The deploy window is 09:00 UTC.", "deploy-window", false));
        AgentMemory second = memoryService.remember(write(principalId,
                "The deploy window is 10:30 UTC.", "deploy-window", true));
        AgentMemory third = memoryService.remember(write(principalId,
                "The deploy window is 11:15 UTC.", "deploy-window", true));

        List<UUID> groupIds = memories.findAll().stream()
                .map(AgentMemory::getConflictGroupId).distinct().toList();
        assertEquals(1, groupIds.size(), "all conflict members share one group: " + groupIds);
        assertNotNull(groupIds.get(0));
        assertEquals(List.of(first.getId(), second.getId(), third.getId()).size(),
                memoryService.activeMemories(principalId).size(),
                "the order is: join the group, flush, then insert the replacement");
    }

    @Test
    void aDifferentOwnerWithTheSameSlotIsIndependent() {
        fixture();
        memoryService.remember(write(principalId, "Agent private deploy window",
                "deploy-window", false));
        memoryService.remember(write(otherPrincipalId, "Other agent deploy window",
                "deploy-window", false));

        assertEquals(2, memories.count());
        assertEquals(AgentMemory.STATE_ACTIVE,
                memories.findAll().stream()
                        .filter(row -> row.getPrincipalId().equals(principalId))
                        .findFirst().orElseThrow().getLifecycleState(),
                "the slot key is partition-local, never global");
        assertEquals(AgentMemory.STATE_ACTIVE,
                memories.findAll().stream()
                        .filter(row -> row.getPrincipalId().equals(otherPrincipalId))
                        .findFirst().orElseThrow().getLifecycleState());
    }

    @Test
    void aNullSlotKeepsTheContentOnlyDedupe() {
        fixture();
        AgentMemory first = memoryService.remember(write(principalId,
                "Deploys happen on Fridays", null, false));
        AgentMemory second = memoryService.remember(write(principalId,
                "Deploys happen on Fridays", null, false));

        assertEquals(first.getId(), second.getId(), "NULL slot is the old NOOP on identical content");
        assertEquals(1, memories.count());
        assertNull(second.getSlotKey());
    }

    @Test
    void aStaleSlotIsStillOccupiedUntilATerminalStateReleasesIt() {
        fixture();
        AgentMemory stale = memoryService.remember(write(principalId,
                "The deploy window is 09:00 UTC.", "deploy-window", false));
        AgentMemory row = memories.findById(stale.getId()).orElseThrow();
        row.setLifecycleState(AgentMemory.STATE_STALE);
        memories.saveAndFlush(row);

        AgentMemory replacement = memoryService.remember(write(principalId,
                "The deploy window is 10:30 UTC.", "deploy-window", false));
        assertEquals(AgentMemory.STATE_SUPERSEDED,
                memories.findById(stale.getId()).orElseThrow().getLifecycleState());
        assertNotNull(replacement.getSupersedesMemoryId());
    }

    @Test
    void identicalContentInTheSameSlotIsADedupeHitNotANewRow() {
        fixture();
        AgentMemory first = memoryService.remember(write(principalId,
                "The deploy window is 09:00 UTC.", "deploy-window", false));
        AgentMemory same = memoryService.remember(write(principalId,
                "The deploy window is 09:00 UTC.", "deploy-window", false));

        assertEquals(first.getId(), same.getId());
        assertEquals(1, memories.count());
        assertEquals(AgentMemory.STATE_ACTIVE, same.getLifecycleState());
        assertFalse(memories.findById(first.getId()).orElseThrow().getLifecycleState()
                .equals(AgentMemory.STATE_SUPERSEDED));
    }

    @Test
    void anUpdateAfterAConflictLeavesAConflictFreeSingleActiveRow() {
        fixture();
        AgentMemory first = memoryService.remember(write(principalId,
                "The deploy window is 09:00 UTC.", "deploy-window", false));
        AgentMemory second = memoryService.remember(write(principalId,
                "The deploy window is 10:30 UTC.", "deploy-window", true));
        AgentMemory resolved = memoryService.remember(write(principalId,
                "The deploy window is 10:30 UTC, approved.", "deploy-window", false));

        AgentMemory resolvedRow = memories.findById(resolved.getId()).orElseThrow();
        assertNull(resolvedRow.getConflictGroupId(),
                "a conflict of one is not a conflict; the update must clear the group");
        assertEquals(2, memories.findAll().stream()
                .filter(row -> AgentMemory.STATE_SUPERSEDED.equals(row.getLifecycleState()))
                .count(), "both former conflict members are superseded history");
        assertEquals(List.of(resolved.getId()),
                memoryService.activeMemories(principalId).stream()
                        .map(AgentMemory::getId).toList());
        assertNotNull(resolvedRow.getSupersedesMemoryId());
        assertEquals(AgentMemory.STATE_SUPERSEDED,
                memories.findById(first.getId()).orElseThrow().getLifecycleState());
        assertEquals(AgentMemory.STATE_SUPERSEDED,
                memories.findById(second.getId()).orElseThrow().getLifecycleState());
    }

    @Test
    void aSlotWithOneRemainingConflictMemberCanTakeANewNonConflictValue() {
        fixture();
        AgentMemory first = memoryService.remember(write(principalId,
                "The deploy window is 09:00 UTC.", "deploy-window", false));
        memoryService.remember(write(principalId,
                "The deploy window is 10:30 UTC.", "deploy-window", true));
        AgentMemory only = memories.findById(first.getId()).orElseThrow();
        only.setLifecycleState(AgentMemory.STATE_INVALIDATED);
        memories.saveAndFlush(only);

        AgentMemory replacement = memoryService.remember(write(principalId,
                "The deploy window is 12:00 UTC.", "deploy-window", false));
        assertEquals(AgentMemory.STATE_ACTIVE, replacement.getLifecycleState());
        assertEquals(1, memoryService.activeMemories(principalId).size());
    }

    private AgentMemoryService.MemoryWrite write(UUID ownerPrincipal, String content,
                                                String slotKey, boolean conflict) {
        return new AgentMemoryService.MemoryWrite(
                new AgentMemoryService.MemoryOwner(AgentMemory.OWNER_KIND_AGENT, null,
                        ownerPrincipal, null), workspaceId, content, AgentMemory.ORIGIN_UI,
                "user-" + ownerPrincipal, false, userId.toString(), List.of(), slotKey, conflict);
    }

    private void fixture() {
        User user = userRepository.saveAndFlush(new User(
                "memory-slot-" + UUID.randomUUID() + "@test.com", "hash", "Memory slot owner"));
        userId = user.getId();
        principalId = savePrincipal("Memory slot principal", userId);
        otherPrincipalId = savePrincipal("Other memory slot principal", userId);
        workspaceId = workspaceFixture.createOwnedWorkspace("Memory slot ws",
                userId.toString()).getId();
    }

    private UUID savePrincipal(String name, UUID owner) {
        AgentPrincipal principal = TestAgentPrincipals.newUserAgentPrincipal(owner);
        principal.setName(name);
        principal.setCreatedByUserId(owner.toString());
        principal.setTemplateSnapshot(objectMapper.createObjectNode());
        return principalRepository.saveAndFlush(principal).getId();
    }
}
