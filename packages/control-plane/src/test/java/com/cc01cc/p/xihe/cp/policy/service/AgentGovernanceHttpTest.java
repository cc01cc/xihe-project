package com.cc01cc.p.xihe.cp.policy.service;

import com.cc01cc.p.xihe.cp.AbstractReusableIntegrationTest;
import com.cc01cc.p.xihe.cp.support.TestWorkspaceCleanup;
import com.cc01cc.p.xihe.cp.principal.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.policy.entity.AuthorizationGrant;
import com.cc01cc.p.xihe.cp.policy.entity.GrantPreset;
import com.cc01cc.p.xihe.cp.policy.entity.GrantPresetBinding;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.workspace.entity.Workspace;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceAgent;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceAgentId;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceRole;
import com.cc01cc.p.xihe.cp.integration.WorkspaceFixture;
import com.cc01cc.p.xihe.cp.policy.AccessScope;
import com.cc01cc.p.xihe.cp.policy.GrantDefaultService;
import com.cc01cc.p.xihe.cp.policy.GrantSources;
import com.cc01cc.p.xihe.cp.policy.PresetGrantMaterializer;
import com.cc01cc.p.xihe.cp.policy.ResourceNamespaces;
import com.cc01cc.p.xihe.cp.policy.ToolFaceRegistry;
import com.cc01cc.p.xihe.cp.principal.repository.AgentPrincipalRepository;
import com.cc01cc.p.xihe.cp.policy.repository.AuthorizationGrantRepository;
import com.cc01cc.p.xihe.cp.policy.repository.GrantPresetBindingRepository;
import com.cc01cc.p.xihe.cp.policy.repository.GrantPresetRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionParticipantRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionRepository;
import com.cc01cc.p.xihe.cp.auth.repository.UserRepository;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceAgentRepository;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceRepository;
import com.cc01cc.p.xihe.cp.integration.TestDataFactory;
import tools.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AgentGovernanceHttpTest extends AbstractReusableIntegrationTest {

    @Autowired private UserRepository users;
    @Autowired private WorkspaceRepository workspaces;
    @Autowired private WorkspaceFixture workspaceFixture;
    @Autowired private GrantPresetRepository presets;
    @Autowired private GrantPresetBindingRepository presetBindings;
    @Autowired private AuthorizationGrantRepository grants;
    @Autowired private GrantDefaultService grantDefaults;
    @Autowired private PresetGrantMaterializer materializer;
    @Autowired private AgentPrincipalRepository principals;
    @Autowired private WorkspaceAgentRepository agentBindings;
    @Autowired private SessionRepository sessions;
    @Autowired private SessionParticipantRepository participants;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ObjectMapper objectMapper;

    private UUID adminId;
    private UUID memberId;
    private UUID externalOwnerId;
    private UUID governanceReaderId;
    private UUID workspaceId;
    private UUID secondaryWorkspaceId;
    private UUID principalId;
    private final List<UUID> roleBindingIds = new ArrayList<>();
    private final List<UUID> sessionIds = new ArrayList<>();

    @BeforeEach
    void createFixtures() {
        User admin = createUser("agent-gov-admin");
        adminId = admin.getId();
        bindRole(admin, "ADMIN");
        Workspace workspace = workspaceFixture.createOwnedWorkspace(
                "Agent governance workspace", adminId.toString());
        workspaceId = workspace.getId();

        User member = createUser("agent-gov-member");
        memberId = member.getId();
        workspaceFixture.bindWorkspaceRole(workspaceId, memberId, WorkspaceRole.VIEWER);

        AgentPrincipal principal = new AgentPrincipal();
        principal.setName("Governance Agent");
        principal.setCreatedByUserId(adminId.toString());
        principal.setAgentOwnerUserId(adminId);
        principal.setOrigin(AgentPrincipal.ORIGIN_USER);
        principal = principals.saveAndFlush(principal);
        principalId = principal.getId();
        agentBindings.saveAndFlush(new WorkspaceAgent(
                principalId.toString(), workspaceId.toString(), objectMapper.createArrayNode()));
    }

    @AfterEach
    void cleanFixtures() {
        for (UUID sessionId : sessionIds) {
            participants.deleteAll(participants.findBySessionIdOrderByOrderIndexAsc(sessionId));
            sessions.deleteById(sessionId);
        }
        if (principalId != null) {
            agentBindings.deleteById(new WorkspaceAgentId(principalId, workspaceId));
            if (secondaryWorkspaceId != null) {
                agentBindings.deleteById(new WorkspaceAgentId(principalId, secondaryWorkspaceId));
            }
            grants.deleteAll(grants.findBySubjectTypeAndSubjectId("agent_principal", principalId));
            principals.deleteById(principalId);
        }
        if (secondaryWorkspaceId != null) {
            workspaceFixture.unbindWorkspace(secondaryWorkspaceId);
            TestWorkspaceCleanup.deleteWorkspace(jdbc, secondaryWorkspaceId);
        }
        if (workspaceId != null) {
            jdbc.update("DELETE FROM audit_logs WHERE CAST(workspace_id AS VARCHAR) = ?",
                    workspaceId.toString());
            workspaceFixture.unbindWorkspace(workspaceId);
            TestWorkspaceCleanup.deleteWorkspace(jdbc, workspaceId);
        }
        for (UUID roleBindingId : roleBindingIds) {
            presetBindings.deleteById(roleBindingId);
        }
        deleteUser(memberId);
        deleteUser(externalOwnerId);
        deleteUser(governanceReaderId);
        deleteUser(adminId);
    }

    @Test
    void governanceCountsUnreadableSessionButRedactsItsTitle() {
        Session session = new Session(workspaceId.toString(), memberId.toString(),
                "Private colleague conversation");
        session.setId(UUID.randomUUID());
        session.setConfigSnapshot(objectMapper.createObjectNode());
        sessions.saveAndFlush(session);
        sessionIds.add(session.getId());
        com.cc01cc.p.xihe.cp.chat.entity.SessionParticipant memberRow =
                new com.cc01cc.p.xihe.cp.chat.entity.SessionParticipant(
                session.getId(), com.cc01cc.p.xihe.cp.chat.entity.SessionParticipant.KIND_AGENT,
                principalId, com.cc01cc.p.xihe.cp.chat.entity.SessionParticipant.ROLE_MEMBER,
                10, com.cc01cc.p.xihe.cp.chat.entity.SessionParticipant.WAKE_ALL_MESSAGES,
                com.cc01cc.p.xihe.cp.chat.entity.SessionParticipant.RESPOND_ALWAYS);
        memberRow.setDeliveryDefaults(new String[] {
                com.cc01cc.p.xihe.cp.chat.entity.SessionParticipant.DELIVERY_TO});
        participants.saveAndFlush(memberRow);

        ResponseEntity<Map> response = getGovernance(adminId);
        assertEquals(HttpStatus.OK, response.getStatusCode(), String.valueOf(response.getBody()));
        Map<String, Object> counts = (Map<String, Object>) response.getBody().get("participationCounts");
        assertEquals(1, counts.get("all"));
        List<Map<String, Object>> rows =
                (List<Map<String, Object>>) response.getBody().get("sessions");
        assertEquals(1, rows.size());
        assertEquals(false, rows.getFirst().get("readable"));
        assertNull(rows.getFirst().get("title"));
        assertFalse(response.getBody().toString().contains("Private colleague conversation"));
        assertTrue(((Map<?, ?>) response.getBody().get("binding")).get("bound").equals(true));
    }

    @Test
    void readableRunResponseContainsOnlySummaryFields() {
        Session session = createSessionWithDefaultToAgent(adminId,
                "Readable governance conversation");
        insertPrivateRun(session);

        ResponseEntity<Map> response = getGovernance(adminId);
        assertEquals(HttpStatus.OK, response.getStatusCode(), String.valueOf(response.getBody()));
        List<Map<String, Object>> runs = (List<Map<String, Object>>) response.getBody().get("runs");
        assertEquals(1, runs.size());
        assertEquals(Set.of("runId", "sessionId", "status", "startedAt", "finishedAt",
                        "trigger", "origin", "parentRunId", "errorCode"),
                runs.getFirst().keySet());
        assertFalse(response.getBody().toString().contains("private-run-prompt"));
        assertFalse(response.getBody().toString().contains("private-tool-result"));
    }

    @Test
    void workspaceMemberWithoutGovernanceAccessIsForbidden() {
        ResponseEntity<Map> response = getGovernance(memberId);
        assertEquals(HttpStatus.FORBIDDEN, response.getStatusCode());
    }

    @Test
    void agentOwnerOutsideWorkspaceReadsGovernanceButNotSessionOrRunContent() {
        externalOwnerId = createUser("agent-gov-external-owner").getId();
        AgentPrincipal principal = principals.findById(principalId).orElseThrow();
        principal.setAgentOwnerUserId(externalOwnerId);
        principals.saveAndFlush(principal);
        createUnreadableSessionAndRun();

        assertGovernanceOnlySummary(externalOwnerId);
    }

    @Test
    void governanceAtomOutsideWorkspaceReadsGovernanceButNotSessionOrRunContent()
            throws Exception {
        governanceReaderId = createUser("agent-gov-reader").getId();
        addGovernanceReadGrant(governanceReaderId);
        createUnreadableSessionAndRun();

        assertGovernanceOnlySummary(governanceReaderId);
    }

    @Test
    void governanceCountsOnlySessionsInRequestedWorkspace() throws Exception {
        governanceReaderId = createUser("agent-gov-reader").getId();
        addGovernanceReadGrant(governanceReaderId);
        Workspace secondaryWorkspace = workspaceFixture.createOwnedWorkspace(
                "Secondary governance workspace", adminId.toString());
        secondaryWorkspaceId = secondaryWorkspace.getId();
        agentBindings.saveAndFlush(new WorkspaceAgent(
                principalId.toString(), secondaryWorkspaceId.toString(),
                objectMapper.createArrayNode()));

        createSessionWithDefaultToAgent(memberId, "Scoped default-TO session");
        createSessionWithAgentRole(secondaryWorkspaceId, adminId, "Other workspace member session",
                com.cc01cc.p.xihe.cp.chat.entity.SessionParticipant.ROLE_MEMBER);

        ResponseEntity<Map> response = getGovernance(governanceReaderId);
        assertEquals(HttpStatus.OK, response.getStatusCode(), String.valueOf(response.getBody()));
        Map<String, Object> counts =
                (Map<String, Object>) response.getBody().get("participationCounts");
        assertEquals(1, counts.get("all"));
        assertEquals(1, counts.get("member"));
        assertEquals(0, counts.get("guard"));
    }

    @Test
    void principalLevelBreakGlassReceiptRouteIsRetired() {
        ResponseEntity<Map> response = postBreakGlass(adminId, Map.of(
                "reason", "resource access", "scope", "user-partition-content",
                "confirm", true));
        assertEquals(HttpStatus.NOT_FOUND, response.getStatusCode());
        assertEquals(0, auditCount());
    }

    private User createUser(String prefix) {
        User user = users.saveAndFlush(new User(
                prefix + "-" + UUID.randomUUID() + "@test.com", "hash", prefix));
        grantDefaults.ensureUserDefault(user);
        return user;
    }

    private void assertGovernanceOnlySummary(UUID actorId) {
        ResponseEntity<Map> response = getGovernance(actorId);
        assertEquals(HttpStatus.OK, response.getStatusCode(), String.valueOf(response.getBody()));
        Map<String, Object> counts =
                (Map<String, Object>) response.getBody().get("participationCounts");
        assertEquals(1, counts.get("all"));
        List<Map<String, Object>> rows =
                (List<Map<String, Object>>) response.getBody().get("sessions");
        assertEquals(1, rows.size());
        assertEquals(false, rows.getFirst().get("readable"));
        assertNull(rows.getFirst().get("title"));
        assertTrue(((List<?>) response.getBody().get("runs")).isEmpty());
        assertFalse(response.getBody().toString().contains("Private colleague conversation"));
        assertFalse(response.getBody().toString().contains("private-run-prompt"));
        assertFalse(response.getBody().toString().contains("private-tool-result"));
    }

    private void createUnreadableSessionAndRun() {
        Session session = createSessionWithDefaultToAgent(memberId,
                "Private colleague conversation");
        insertPrivateRun(session);
    }

    private Session createSessionWithDefaultToAgent(UUID ownerId, String title) {
        Session session = createSessionWithAgentRole(workspaceId, ownerId, title,
                com.cc01cc.p.xihe.cp.chat.entity.SessionParticipant.ROLE_MEMBER);
        participants.findBySessionIdOrderByOrderIndexAsc(session.getId()).forEach(row -> {
            row.setDeliveryDefaults(new String[] {
                    com.cc01cc.p.xihe.cp.chat.entity.SessionParticipant.DELIVERY_TO});
            participants.saveAndFlush(row);
        });
        return session;
    }

    private Session createSessionWithAgentRole(UUID sessionWorkspaceId, UUID ownerId,
                                               String title, String participantRole) {
        Session session = new Session(
                sessionWorkspaceId.toString(), ownerId.toString(), title);
        session.setId(UUID.randomUUID());
        session.setConfigSnapshot(objectMapper.createObjectNode());
        sessions.saveAndFlush(session);
        sessionIds.add(session.getId());
        participants.saveAndFlush(new com.cc01cc.p.xihe.cp.chat.entity.SessionParticipant(
                session.getId(), com.cc01cc.p.xihe.cp.chat.entity.SessionParticipant.KIND_AGENT,
                principalId, participantRole,
                10, com.cc01cc.p.xihe.cp.chat.entity.SessionParticipant.WAKE_ALL_MESSAGES,
                com.cc01cc.p.xihe.cp.chat.entity.SessionParticipant.RESPOND_ALWAYS));
        return session;
    }

    private void insertPrivateRun(Session session) {
        UUID branchId = jdbc.queryForObject(
                "SELECT id FROM session_branches WHERE session_id = ? AND parent_branch_id IS NULL",
                UUID.class, session.getId());
        jdbc.update("""
                INSERT INTO chat_runs (
                    id, agent_principal_id, session_id, branch_id, user_id, workspace_id,
                    idempotency_key, request_hash, status, origin, error_detail
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """, UUID.randomUUID(), principalId, session.getId(), branchId, memberId,
                workspaceId, UUID.randomUUID().toString(), "a".repeat(64), "failed",
                "user_submission", "private-run-prompt private-tool-result");
    }

    private void addGovernanceReadGrant(UUID actorId) throws Exception {
        AuthorizationGrant grant = new AuthorizationGrant();
        grant.setGranterType("user");
        grant.setGranterId(actorId);
        grant.setSubjectType("user");
        grant.setSubjectId(actorId);
        grant.setSource(GrantSources.ASSIGNED);
        grant.setScopeType("workspace");
        grant.setScopeId(workspaceId);
        grant.setReadState("read");
        grant.setPermissions(objectMapper.readTree("[{\"actionClass\":\""
                + ToolFaceRegistry.ACTION_AGENT_GOVERNANCE_READ + "\",\"resource\":\""
                + ResourceNamespaces.agentResource(principalId) + "\"}]"));
        grants.saveAndFlush(grant);
    }

    private void bindRole(User user, String roleName) {
        GrantPreset role = presets.findByName(roleName)
                .orElseThrow(() -> new IllegalStateException(roleName + " preset missing"));
        GrantPresetBinding binding = presetBindings.saveAndFlush(new GrantPresetBinding(
                role.getId(), "user", user.getId(), AccessScope.INSTANCE, null, user.getId()));
        roleBindingIds.add(binding.getId());
        materializer.materializeSubject("user", user.getId(), user.getId(), null);
    }

    private ResponseEntity<Map> getGovernance(UUID actor) {
        return exchange(actor, HttpMethod.GET, "/governance?workspaceId=" + workspaceId, null);
    }

    private ResponseEntity<Map> postBreakGlass(UUID actor, Object body) {
        return exchange(actor, HttpMethod.POST, "/break-glass", body);
    }

    private ResponseEntity<Map> exchange(UUID actor, HttpMethod method, String suffix, Object body) {
        String token = TestDataFactory.createGlobalToken(actor.toString(),
                users.findById(actor).orElseThrow().getEmail(), "USER", 0);
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(token);
        headers.setContentType(MediaType.APPLICATION_JSON);
        return restClient.exchange(url("/api/v1/agent-principals/" + principalId + suffix),
                method, new HttpEntity<>(body, headers), Map.class);
    }

    private int auditCount() {
        return jdbc.queryForObject(
                "SELECT count(*) FROM audit_logs "
                        + "WHERE action = 'agent_owner_break_glass_requested' "
                        + "AND CAST(resource_id AS VARCHAR) = ?",
                Integer.class, principalId.toString());
    }

    private void deleteUser(UUID userId) {
        if (userId == null) {
            return;
        }
        jdbc.update("DELETE FROM audit_logs WHERE user_id = CAST(? AS UUID)", userId.toString());
        grants.deleteAll(grants.findBySubjectTypeAndSubjectId("user", userId));
        presetBindings.deleteAll(presetBindings.findBySubjectTypeAndSubjectId("user", userId));
        users.deleteById(userId);
    }
}
