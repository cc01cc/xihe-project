package com.cc01cc.p.xihe.cp.service;

import com.cc01cc.p.xihe.cp.AbstractReusableIntegrationTest;
import com.cc01cc.p.xihe.cp.entity.AgentMemory;
import com.cc01cc.p.xihe.cp.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.entity.User;
import com.cc01cc.p.xihe.cp.integration.WorkspaceFixture;
import com.cc01cc.p.xihe.cp.repository.AgentMemoryRepository;
import com.cc01cc.p.xihe.cp.repository.AgentPrincipalRepository;
import com.cc01cc.p.xihe.cp.repository.AuthorizationGrantRepository;
import com.cc01cc.p.xihe.cp.repository.UserRepository;
import com.cc01cc.p.xihe.cp.repository.WorkspaceRepository;
import tools.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * task-1931: the CP injection read face must never widen past the run's own agent partition.
 *
 * <p>The current selection rule is {@code owner_kind=agent} plus the run principal. These cases
 * construct the already-allowed {@code user} / {@code agent_user} shapes directly against
 * PostgreSQL, so they prove the read boundary before task-2006/2007 finish their write channels.
 * This is a negative suite: the only admitted entry is the caller's own agent memory.</p>
 */
class MemoryInjectionPrivacyTest extends AbstractReusableIntegrationTest {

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
    private UUID otherUserId;
    private UUID principalId;
    private UUID workspaceId;

    @AfterEach
    void cleanFixtures() {
        memories.deleteAll();
        if (principalId != null) {
            grantRepository.deleteAll(
                    grantRepository.findBySubjectTypeAndSubjectId("agent_principal", principalId));
            principalRepository.deleteById(principalId);
            principalId = null;
        }
        if (workspaceId != null) {
            workspaceFixture.unbindWorkspace(workspaceId);
            workspaceRepository.deleteById(workspaceId);
            workspaceId = null;
        }
        deleteUser(userId);
        userId = null;
        deleteUser(otherUserId);
        otherUserId = null;
    }

    @Test
    void anotherOwnersUserPartitionsAreNeverInjected() {
        fixture();
        saveAgentMemory("own assertion");
        insertMemory(AgentMemory.OWNER_KIND_USER, otherUserId, null,
                "A user's private partition");
        insertMemory(AgentMemory.OWNER_KIND_AGENT_USER, null, otherUserId,
                "A shared agent-user partition for another user");

        Map<String, Object> view = injection.snapshot(principalId, workspaceId, 24, 4_000);

        assertEquals(AgentMemoryInjectionService.STATUS_READY, view.get("status"));
        assertEquals(List.of("own assertion"), contents(view),
                "user/agent_user rows must not enter a run whose principal owns only agent memory");
    }

    @Test
    void anotherOwnersPartitionDoesNotConsumeTheEntryBudget() {
        fixture();
        insertMemory(AgentMemory.OWNER_KIND_USER, otherUserId, null,
                "x".repeat(4_000));
        insertMemory(AgentMemory.OWNER_KIND_AGENT_USER, null, otherUserId,
                "y".repeat(4_000));
        saveAgentMemory("own assertion");

        Map<String, Object> view = injection.snapshot(principalId, workspaceId, 1, 4_000);

        assertEquals(AgentMemoryInjectionService.STATUS_READY, view.get("status"),
                "foreign rows must be filtered before the entry/token cut, not charged then dropped");
        assertEquals(1, entries(view).size());
        assertTrue(contents(view).contains("own assertion"));
        assertEquals(false, view.get("truncated"));
    }

    // ---------------------------------------------------------------------------------------
    // fixtures / helpers
    // ---------------------------------------------------------------------------------------

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> entries(Map<String, Object> view) {
        return (List<Map<String, Object>>) view.get("entries");
    }

    private static List<String> contents(Map<String, Object> view) {
        return entries(view).stream().map(entry -> (String) entry.get("content")).toList();
    }

    private void fixture() {
        userId = createUser("privacy-owner").getId();
        otherUserId = createUser("privacy-other").getId();
        principalId = savePrincipal("Privacy principal", userId);
        workspaceId = workspaceFixture.createOwnedWorkspace(
                "Memory privacy ws", userId.toString()).getId();
    }

    private User createUser(String prefix) {
        return userRepository.saveAndFlush(new User(
                prefix + "-" + UUID.randomUUID() + "@test.com", "hash", prefix));
    }

    private UUID savePrincipal(String name, UUID owner) {
        AgentPrincipal principal = com.cc01cc.p.xihe.cp.support.TestAgentPrincipals
                .newUserAgentPrincipal(owner);
        principal.setName(name);
        principal.setCreatedByUserId(owner.toString());
        principal.setTemplateSnapshot(objectMapper.createObjectNode());
        return principalRepository.saveAndFlush(principal).getId();
    }

    private void saveAgentMemory(String content) {
        AgentMemory memory = new AgentMemory();
        memory.setOwnerKind(AgentMemory.OWNER_KIND_AGENT);
        memory.setPrincipalId(principalId);
        memory.setContent(content);
        memory.setContentSha256(sha256(content));
        memory.setOrigin(AgentMemory.ORIGIN_UI);
        memory.setSourceRef("test-" + UUID.randomUUID());
        memory.setLifecycleState(AgentMemory.STATE_ACTIVE);
        memory.setUpdatedAt(Instant.now());
        memories.saveAndFlush(memory);
    }

    /**
     * The user/agent_user shapes have no production writer yet (task-2006/2007). Insert the row
     * with the exact V267 columns so the negative case exercises the read predicate, not a service
     * shortcut.
     */
    private void insertMemory(String ownerKind, UUID ownerUserId, UUID subjectUserId, String content) {
        UUID rowPrincipalId = null;
        UUID rowUserId = null;
        if (AgentMemory.OWNER_KIND_USER.equals(ownerKind)) {
            if (ownerUserId == null) {
                throw new IllegalArgumentException("a user row requires user_id");
            }
            rowUserId = ownerUserId;
        } else if (AgentMemory.OWNER_KIND_AGENT_USER.equals(ownerKind)) {
            if (subjectUserId == null) {
                throw new IllegalArgumentException("an agent_user row requires subject_user_id");
            }
            rowPrincipalId = principalId;
        } else {
            throw new IllegalArgumentException("unsupported owner kind: " + ownerKind);
        }
        jdbcTemplate.update("""
                INSERT INTO memories (
                    owner_kind, user_id, principal_id, subject_user_id, content,
                    content_sha256, origin, source_ref, lifecycle_state, injectable
                ) VALUES (?, ?, ?, ?, ?, ?, 'ui', ?, 'active', true)
                """,
                ownerKind, rowUserId, rowPrincipalId, subjectUserId, content, sha256(content),
                "test-" + UUID.randomUUID());
    }

    private static String sha256(String content) {
        return AgentMemoryNormalizer.sha256Hex(AgentMemoryNormalizer.normalize(content));
    }

    private void deleteUser(UUID id) {
        if (id == null) {
            return;
        }
        jdbcTemplate.update("DELETE FROM audit_logs WHERE user_id = CAST(? AS UUID)", id.toString());
        grantRepository.deleteAll(grantRepository.findBySubjectTypeAndSubjectId("user", id));
        userRepository.deleteById(id);
    }
}
