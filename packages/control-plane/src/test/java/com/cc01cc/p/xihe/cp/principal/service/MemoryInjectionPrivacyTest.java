package com.cc01cc.p.xihe.cp.principal.service;


import com.cc01cc.p.xihe.cp.support.TestWorkspaceCleanup;

import com.cc01cc.p.xihe.cp.AbstractReusableIntegrationTest;
import com.cc01cc.p.xihe.cp.config.ConfigService;
import com.cc01cc.p.xihe.cp.principal.entity.AgentMemory;
import com.cc01cc.p.xihe.cp.principal.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.integration.TestDataFactory;
import com.cc01cc.p.xihe.cp.integration.WorkspaceFixture;
import com.cc01cc.p.xihe.cp.principal.repository.AgentMemoryRepository;
import com.cc01cc.p.xihe.cp.principal.repository.AgentPrincipalRepository;
import com.cc01cc.p.xihe.cp.policy.repository.AuthorizationGrantRepository;
import com.cc01cc.p.xihe.cp.auth.repository.UserRepository;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceRepository;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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
    @Autowired private ConfigService configService;
    @Autowired private MemoryInjectionPrivacyService privacy;
    @Autowired private WorkspaceFixture workspaceFixture;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private JdbcTemplate jdbcTemplate;

    private UUID userId;
    private String userEmail;
    private UUID otherUserId;
    private UUID principalId;
    private UUID workspaceId;

    @AfterEach
    void cleanFixtures() {
        jdbcTemplate.update("DELETE FROM audit_logs WHERE resource_type = 'agent_memory'");
        jdbcTemplate.update("DELETE FROM config_audit WHERE domain = 'user-preference'");
        jdbcTemplate.update("DELETE FROM config WHERE domain = 'user-preference'");
        jdbcTemplate.update("DELETE FROM memory_refs");
        memories.deleteAll();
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
        deleteUser(userId);
        userId = null;
        userEmail = null;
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

    @Test
    void otherUsersRowsAreOutsideTheVerifiedActingSubjectEvenWhenOneShareName() {
        fixture();
        saveAgentMemory("agent private");
        insertMemory(AgentMemory.OWNER_KIND_USER, otherUserId, null, "other user row");
        insertMemory(AgentMemory.OWNER_KIND_AGENT_USER, null, otherUserId, "other shared row");

        Map<String, Object> view = injection.snapshot(principalId, workspaceId,
                "run-" + UUID.randomUUID(), userId, userId, 24, 4_000);

        assertEquals(List.of("agent private"), contents(view),
                "the verified acting user must not widen to another user's rows");
        assertEquals(0, view.get("filteredCount"),
                "foreign rows are excluded by the owner predicate and never become candidates");
    }

    @Test
    void configApiOptOutStopsUserAndAgentUserButKeepsAgentMemory() {
        fixture();
        saveAgentMemory("agent private");
        insertMemory(AgentMemory.OWNER_KIND_USER, userId, null, "my user row");
        insertMemory(AgentMemory.OWNER_KIND_AGENT_USER, null, userId, "my shared row");
        assertEquals(MemoryInjectionPrivacyService.OPT_OUT_OFF,
                configService.resolve(MemoryInjectionPrivacyService.DOMAIN,
                        MemoryInjectionPrivacyService.KEY, userId, null));
        assertFalse(privacy.optedOut(userId));

        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(TestDataFactory.createGlobalToken(
                userId.toString(), userEmail, "USER", 0));
        headers.setContentType(MediaType.APPLICATION_JSON);
        ResponseEntity<Map> write = restClient.exchange(
                url("/api/v1/config/user/user-preference"), HttpMethod.PUT,
                new HttpEntity<>(Map.of(MemoryInjectionPrivacyService.KEY,
                        MemoryInjectionPrivacyService.OPT_OUT_ON), headers), Map.class);
        assertEquals(HttpStatus.OK, write.getStatusCode(), String.valueOf(write.getBody()));
        assertEquals(MemoryInjectionPrivacyService.OPT_OUT_ON,
                configService.resolve(MemoryInjectionPrivacyService.DOMAIN,
                        MemoryInjectionPrivacyService.KEY, userId, null));
        assertTrue(privacy.optedOut(userId));

        Map<String, Object> view = injection.snapshot(principalId, workspaceId,
                "run-" + UUID.randomUUID(), userId, userId, 24, 4_000);

        assertEquals(List.of("agent private"), contents(view),
                "opt-out removes the user/agent_user partitions, never the agent's own rows");
        assertTrue(diagnostics(view).contains(
                AgentMemoryInjectionService.DIAGNOSTIC_USER_PARTITION_FILTERED));
    }

    @Test
    void sensitiveKindRequiresExplicitInjectableAndARef() {
        fixture();
        AgentMemory nonInjectable = saveAgentMemory("non-injectable credential");
        nonInjectable.setMemoryKind(AgentMemory.MEMORY_KIND_CREDENTIAL);
        nonInjectable.setInjectable(false);
        memories.saveAndFlush(nonInjectable);
        AgentMemory withoutRef = saveAgentMemory("identity without provenance");
        withoutRef.setMemoryKind(AgentMemory.MEMORY_KIND_IDENTITY);
        memories.saveAndFlush(withoutRef);
        AgentMemory admitted = saveAgentMemory("explicitly injectable identity with provenance");
        admitted.setMemoryKind(AgentMemory.MEMORY_KIND_IDENTITY);
        memories.saveAndFlush(admitted);
        insertRef(admitted.getId(), "session", UUID.randomUUID().toString(), null);

        Map<String, Object> view = injection.snapshot(principalId, workspaceId, 24, 4_000);

        assertEquals(List.of("explicitly injectable identity with provenance"), contents(view),
                "a sensitive kind needs both the explicit marker and a provenance ref");
        assertTrue(diagnostics(view).contains(
                AgentMemoryInjectionService.DIAGNOSTIC_SENSITIVE_FILTERED));
        assertEquals(1, view.get("filteredCount"),
                "the injectable sensitive row without a ref is filtered");
    }

    @Test
    void sensitiveRowsWithoutRefsAreFilteredBeforeTheBudget() {
        fixture();
        AgentMemory sensitive = saveAgentMemory("sensitive but unpinned");
        sensitive.setMemoryKind(AgentMemory.MEMORY_KIND_CREDENTIAL);
        sensitive.setPinned(true);
        sensitive.setPinnedBy(AgentMemory.ORIGIN_UI);
        memories.saveAndFlush(sensitive);
        saveAgentMemory("general assertion");

        Map<String, Object> view = injection.snapshot(principalId, workspaceId, 1, 4_000);

        assertEquals(List.of("general assertion"), contents(view),
                "an unref'd sensitive row must not occupy the one entry slot");
        assertEquals(1, view.get("filteredCount"));
        assertTrue(diagnostics(view).contains(
                AgentMemoryInjectionService.DIAGNOSTIC_SENSITIVE_FILTERED));
    }

    @Test
    void injectionAuditHasNoContentOrLocator() {
        fixture();
        String marker = "audit-marker-" + UUID.randomUUID();
        AgentMemory memory = saveAgentMemory(marker);
        insertRef(memory.getId(), "file", "docs/private.md",
                "file:///srv/private/" + marker);
        insertMemory(AgentMemory.OWNER_KIND_USER, userId, null, "user audit row");
        insertMemory(AgentMemory.OWNER_KIND_AGENT_USER, null, userId, "shared audit row");

        injection.snapshot(principalId, workspaceId, "run-" + UUID.randomUUID(), userId,
                userId, 24, 4_000);

        List<String> details = jdbcTemplate.queryForList("""
                SELECT details FROM audit_logs
                WHERE action = 'memory_injected' AND resource_id = ?
                ORDER BY created_at DESC
                """, String.class, principalId.toString());
        assertTrue(details.stream().anyMatch(detail -> detail.contains(memory.getId().toString())),
                "the admitted memory id is the audit's joinable evidence");
        assertTrue(details.stream().noneMatch(detail -> detail.contains(marker)),
                "audit must not carry the memory body");
        assertTrue(details.stream().noneMatch(detail -> detail.contains("file:///srv/private/")),
                "audit must not carry a raw ref locator");
        JsonNode detail = objectMapper.readTree(details.getFirst());
        assertEquals("mixed", detail.path("ownerKind").asText(),
                "one audit row must not claim every admitted memory is agent-owned");
        assertTrue(hasOwnerKind(detail, AgentMemory.OWNER_KIND_AGENT));
        assertTrue(hasOwnerKind(detail, AgentMemory.OWNER_KIND_USER));
        assertTrue(hasOwnerKind(detail, AgentMemory.OWNER_KIND_AGENT_USER));
    }

    @Test
    void missingActingUserFailsClosedForUserPartitions() {
        fixture();
        saveAgentMemory("agent private");
        insertMemory(AgentMemory.OWNER_KIND_USER, userId, null, "my user row");

        Map<String, Object> view = injection.snapshot(principalId, workspaceId, 24, 4_000);

        assertEquals(List.of("agent private"), contents(view),
                "no verified acting user means no user partition; absence must not widen");
        assertEquals(0, view.get("filteredCount"),
                "the user partition was never read, so nothing was rejected after budget");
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

    private static boolean hasOwnerKind(JsonNode detail, String ownerKind) {
        for (JsonNode kind : detail.path("ownerKinds")) {
            if (ownerKind.equals(kind.asText())) {
                return true;
            }
        }
        return false;
    }

    @SuppressWarnings("unchecked")
    private static List<String> diagnostics(Map<String, Object> view) {
        return (List<String>) view.get("diagnostics");
    }

    private void fixture() {
        User user = createUser("privacy-owner");
        userId = user.getId();
        userEmail = user.getEmail();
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

    private AgentMemory saveAgentMemory(String content) {
        AgentMemory memory = new AgentMemory();
        memory.setOwnerKind(AgentMemory.OWNER_KIND_AGENT);
        memory.setPrincipalId(principalId);
        memory.setContent(content);
        memory.setContentSha256(sha256(content));
        memory.setOrigin(AgentMemory.ORIGIN_UI);
        memory.setSourceRef("test-" + UUID.randomUUID());
        memory.setLifecycleState(AgentMemory.STATE_ACTIVE);
        memory.setUpdatedAt(Instant.now());
        return memories.saveAndFlush(memory);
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
                    content_sha256, origin, source_ref, lifecycle_state, memory_kind, injectable
                ) VALUES (?, ?, ?, ?, ?, ?, 'ui', ?, 'active', 'general', true)
                """,
                ownerKind, rowUserId, rowPrincipalId, subjectUserId, content, sha256(content),
                "test-" + UUID.randomUUID());
    }

    private void insertRef(UUID memoryId, String refKind, String refId, String locator) {
        jdbcTemplate.update("""
                INSERT INTO memory_refs (memory_id, ref_kind, ref_id, locator)
                VALUES (?, ?, ?, ?)
                """, memoryId, refKind, refId, locator);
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
