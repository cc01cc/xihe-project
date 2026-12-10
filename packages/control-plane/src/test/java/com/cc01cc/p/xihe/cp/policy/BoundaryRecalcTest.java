package com.cc01cc.p.xihe.cp.policy;

import org.springframework.jdbc.core.JdbcTemplate;

import com.cc01cc.p.xihe.cp.support.TestWorkspaceCleanup;

import com.cc01cc.p.xihe.cp.support.TestAgentPrincipals;
import com.cc01cc.p.xihe.cp.integration.WorkspaceFixture;

import com.cc01cc.p.xihe.cp.AbstractReusableIntegrationTest;
import com.cc01cc.p.xihe.cp.principal.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.policy.entity.AuthorizationGrant;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.workspace.entity.Workspace;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceAgent;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceAgentId;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceRole;
import com.cc01cc.p.xihe.cp.principal.repository.AgentPrincipalRepository;
import com.cc01cc.p.xihe.cp.policy.repository.AuthorizationGrantRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionRepository;
import com.cc01cc.p.xihe.cp.auth.repository.UserRepository;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceAgentRepository;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceRepository;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class BoundaryRecalcTest extends AbstractReusableIntegrationTest {

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private PolicyEngine policyEngine;

    @Autowired
    private AgentPrincipalRepository agentPrincipalRepository;

    @Autowired
    private AuthorizationGrantRepository grantRepository;

    @Autowired
    private WorkspaceAgentRepository workspaceAgentRepository;

    @Autowired
    private SessionRepository sessionRepository;

    @Autowired
    private WorkspaceRepository workspaceRepository;

    @Autowired
    private WorkspaceFixture workspaceFixture;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private ObjectMapper objectMapper;

    private String userId;
    private UUID workspaceId;
    private UUID principalId;
    private final List<UUID> sessionIds = new ArrayList<>();
    private final List<UUID> grantIds = new ArrayList<>();
    private final List<WorkspaceAgentId> workspaceAgentIds = new ArrayList<>();

    @AfterEach
    void cleanFixtures() {
        grantRepository.deleteAllById(grantIds);
        sessionIds.forEach(sessionRepository::deleteById);
        workspaceAgentRepository.deleteAllById(workspaceAgentIds);
        if (principalId != null) {
            grantRepository.deleteAll(grantRepository.findBySubjectTypeAndSubjectId(
                    GrantPrincipalPathResolver.AGENT_PRINCIPAL, principalId));
            agentPrincipalRepository.deleteById(principalId);
        }
        if (workspaceId != null) {
            workspaceFixture.unbindWorkspace(workspaceId);
            TestWorkspaceCleanup.deleteWorkspace(jdbcTemplate, workspaceId);
        }
        if (userId != null) {
            userRepository.deleteById(UUID.fromString(userId));
        }
    }

    @Test
    void appendedDirectGrantTakesEffectAtNextToolCallAndRevocationRestoresDeny() {
        User user = userRepository.save(new User("boundary-grant-" + UUID.randomUUID() + "@test.com",
                "hash", "Boundary recalc grant test"));
        userId = user.getId().toString();
        Workspace workspace = workspaceFixture.createOwnedWorkspace("Boundary recalc grant test", userId);
        workspaceId = workspace.getId();
        workspaceFixture.bindWorkspaceRole(workspaceId.toString(), userId, WorkspaceRole.OWNER);

        AgentPrincipal principal = TestAgentPrincipals.newUserAgentPrincipal(user.getId());
        principal.setName("Boundary recalc agent");
        principal.setCreatedByUserId(userId);
        principal.setTemplateSnapshot(objectMapper.createObjectNode());
        principalId = agentPrincipalRepository.saveAndFlush(principal).getId();

        addGrant(GrantPrincipalPathResolver.AGENT_PRINCIPAL, principalId, "assigned", null, null,
                atoms("read", "write"));
        bindPrincipal(workspaceId, atoms("read", "write", "SPAWN_AGENT"));
        Session session = saveAgentSession(workspaceId, userId, "Boundary recalc agent",
                atoms("read", "write", "SPAWN_AGENT"));

        String spawnBody = "{\"params\":{\"arguments\":{\"prompt\":\"boundary recalc\"}}}";
        assertFalse(gateAllowsSpawn(session, spawnBody),
                "I4（仅工具调用边界重算）：主体默认权限集不含 SPAWN_AGENT 时，工具调用边界必须拒绝");

        UUID appended = addGrant(GrantPrincipalPathResolver.AGENT_PRINCIPAL, principalId, "assigned",
                "user", UUID.fromString(userId), atoms("SPAWN_AGENT"));
        assertTrue(gateAllowsSpawn(session, spawnBody),
                "I4（追加授权下一工具生效）：追加 direct grant 后的下一次工具调用必须放行");

        grantRepository.deleteById(appended);
        grantIds.remove(appended);
        assertFalse(gateAllowsSpawn(session, spawnBody),
                "I4（追加授权下一工具生效）：撤销该 direct grant 后的下一次工具调用必须恢复拒绝");
    }

    @Test
    void bindingCapChangeTakesEffectAtNextToolCall() {
        User user = userRepository.save(new User("boundary-cap-" + UUID.randomUUID() + "@test.com",
                "hash", "Boundary recalc cap test"));
        userId = user.getId().toString();
        Workspace workspace = workspaceFixture.createOwnedWorkspace("Boundary recalc cap test", userId);
        workspaceId = workspace.getId();
        workspaceFixture.bindWorkspaceRole(workspaceId.toString(), userId, WorkspaceRole.OWNER);

        AgentPrincipal principal = TestAgentPrincipals.newUserAgentPrincipal(user.getId());
        principal.setName("Boundary recalc cap agent");
        principal.setCreatedByUserId(userId);
        principal.setTemplateSnapshot(objectMapper.createObjectNode());
        principalId = agentPrincipalRepository.saveAndFlush(principal).getId();

        addGrant(GrantPrincipalPathResolver.AGENT_PRINCIPAL, principalId, "assigned", null, null,
                atoms("read", "write"));
        bindPrincipal(workspaceId, atoms("read"));
        Session session = saveAgentSession(workspaceId, userId, "Boundary recalc cap agent",
                atoms("read", "write"));

        String writeBody = "{\"params\":{\"arguments\":{\"path\":\"src/main.java\"}}}";
        assertFalse(gateAllowsWrite(session, writeBody),
                "I4（驱动者切换下一工具生效）：Workspace binding cap 未含 write 时，工具调用边界必须拒绝");

        setBindingCap(workspaceId, atoms("read", "write"));
        assertTrue(gateAllowsWrite(session, writeBody),
                "I4（驱动者切换下一工具生效）：放宽 workspace_agents.permissions_snapshot 后的下一次工具调用必须放行");

        setBindingCap(workspaceId, atoms("read"));
        assertFalse(gateAllowsWrite(session, writeBody),
                "I4（驱动者切换下一工具生效）：收紧 workspace_agents.permissions_snapshot 后的下一次工具调用必须拒绝");
    }

    @Test
    void evaluationExceptionFailsClosedToDeny() {
        UnitFixture corruptRow = unitFixture();
        AuthorizationGrant corrupt = new AuthorizationGrant();
        corrupt.setId(UUID.randomUUID());
        corrupt.setSubjectType(GrantPrincipalPathResolver.AGENT_PRINCIPAL);
        corrupt.setSubjectId(corruptRow.principalId());
        corrupt.setSource("default");
        corrupt.setPermissions(objectMapper.getNodeFactory().textNode("not-an-atom-array"));
        when(corruptRow.grantRepository().findScopedGrants(
                eq(GrantPrincipalPathResolver.AGENT_PRINCIPAL), eq(corruptRow.principalId()), any(), any()))
                .thenReturn(List.of(corrupt));
        assertFalse(corruptRow.service().allows(corruptRow.request()),
                "I4（评估异常 = fail-closed 拒绝）：损坏的 grant 行触发评估异常时必须拒绝而非放行");

        UnitFixture brokenPath = unitFixture();
        doThrow(new IllegalArgumentException("Session principal path is invalid"))
                .when(brokenPath.resolver()).resolveAgent(any(), any(), any(), any(), any());
        assertFalse(brokenPath.service().allows(brokenPath.request()),
                "I4（评估异常 = fail-closed 拒绝）：主体路径解析异常必须 fail-closed 拒绝");
    }

    @Test
    void unexpectedEvaluationRuntimeExceptionNeverAllows() {
        UnitFixture unit = unitFixture();
        when(unit.grantRepository().findScopedGrants(
                eq(GrantPrincipalPathResolver.AGENT_PRINCIPAL), eq(unit.principalId()), any(), any()))
                .thenThrow(new IllegalStateException("simulated evaluation failure"));

        IllegalStateException thrown = assertThrows(IllegalStateException.class,
                () -> unit.service().allows(unit.request()),
                "I4（评估异常 = fail-closed 拒绝）：未预期的评估异常绝不能被转成放行");
        assertEquals("simulated evaluation failure", thrown.getMessage(),
                "I4（评估异常 = fail-closed 拒绝）：非 IllegalArgumentException 的评估异常必须上抛为错误，"
                        + "工具调用不得被执行");
    }

    @Test
    void singleEvaluationReadsStateOnceWithoutReread() {
        UnitFixture unit = unitFixture();
        AuthorizationGrant initial = grantRow(unit.principalId(), atoms("read"));
        AuthorizationGrant midFlightChange = grantRow(unit.principalId(), atoms("read", "SPAWN_AGENT"));
        AtomicInteger reads = new AtomicInteger();
        when(unit.grantRepository().findScopedGrants(
                eq(GrantPrincipalPathResolver.AGENT_PRINCIPAL), eq(unit.principalId()), any(), any()))
                .thenAnswer(invocation -> {
                    if (reads.incrementAndGet() == 1) {
                        return List.of(initial);
                    }
                    return List.of(midFlightChange);
                });

        assertFalse(unit.service().allows(unit.request()),
                "I4（评估内不重读）：单次评估必须只使用其开始时读取的快照，"
                        + "不得在评估中重读到更宽的状态");
        assertEquals(1, reads.get(),
                "I4（评估内不重读）：单次评估只读取一次 grant 状态");
        verify(unit.grantRepository(), times(1))
                .findScopedGrants(eq(GrantPrincipalPathResolver.AGENT_PRINCIPAL), eq(unit.principalId()),
                        any(), any());
        verify(unit.bindingRepository(), times(1)).findById(any(WorkspaceAgentId.class));
        verify(unit.resolver(), times(1))
                .resolveAgent(anyString(), anyString(), anyString(), any(), any());
    }

    private record UnitFixture(AuthorizationGrantRepository grantRepository,
                               WorkspaceAgentRepository bindingRepository,
                               GrantPrincipalPathResolver resolver,
                               GrantAuthorizationService service,
                               UUID principalId,
                               PolicyRequest request) {}

    private UnitFixture unitFixture() {
        UUID workspaceId = UUID.randomUUID();
        String userId = UUID.randomUUID().toString();
        String sessionId = UUID.randomUUID().toString();
        UUID principalId = UUID.randomUUID();

        AuthorizationGrantRepository grantRepository = mock(AuthorizationGrantRepository.class);
        AgentPrincipalRepository principalRepository = mock(AgentPrincipalRepository.class);
        WorkspaceAgentRepository bindingRepository = mock(WorkspaceAgentRepository.class);
        GrantPrincipalPathResolver resolver = mock(GrantPrincipalPathResolver.class);
        WorkspaceRepository workspaceRepository = mock(WorkspaceRepository.class);
        WorkspaceMembershipService memberships = mock(WorkspaceMembershipService.class);

        AgentPrincipal principal = TestAgentPrincipals.newUserAgentPrincipal(UUID.fromString(userId));
        principal.setId(principalId);
        principal.setTemplateSnapshot(objectMapper.createObjectNode());
        when(principalRepository.findById(principalId)).thenReturn(Optional.of(principal));
        when(workspaceRepository.findByIdAndDeletedAtIsNull(workspaceId))
                .thenReturn(Optional.of(new Workspace("unit workspace")));
        when(memberships.isMember(any(), any())).thenReturn(true);
        when(bindingRepository.findById(any(WorkspaceAgentId.class))).thenReturn(Optional.of(
                new WorkspaceAgent(principalId.toString(), workspaceId.toString(),
                        atoms("read", "write", "SPAWN_AGENT"))));

        Session session = new Session(workspaceId.toString(), userId, "unit session");
        session.setId(UUID.fromString(sessionId));
        com.cc01cc.p.xihe.cp.chat.service.SessionReadService.SessionPathView sessionPathView =
                new com.cc01cc.p.xihe.cp.chat.service.SessionReadService.SessionPathView(
                        session.getId(), session.getUserId(), session.getWorkspaceId(),
                        principalId.toString(), session.getSpawnedFromSessionId(),
                        session.getSpawnedFromRunId(), session.getSpawnedAt(), session.getKind());
        when(resolver.resolveAgent(userId, workspaceId.toString(), sessionId, null, null))
                .thenReturn(new GrantPrincipalPathResolver.AgentPath(principalId, List.of(sessionPathView)));

        GrantAuthorizationService service = new GrantAuthorizationService(grantRepository,
                mock(com.cc01cc.p.xihe.cp.chat.repository.ChatRunRepository.class),
                principalRepository, bindingRepository, resolver, new GrantIntersectionEvaluator(),
                workspaceRepository, memberships, mock(SessionTemporaryGrantStore.class),
                mock(com.cc01cc.p.xihe.cp.chat.service.SessionParticipantService.class),
                mock(com.cc01cc.p.xihe.cp.auth.CapabilityProjectionService.class));
        PolicyRequest request = new PolicyRequest("spawn_agent", List.of("SPAWN_AGENT"), List.of("*"),
                ToolShape.STRUCTURED, userId, workspaceId.toString(), sessionId, null, null);
        return new UnitFixture(grantRepository, bindingRepository, resolver, service, principalId, request);
    }

    private AuthorizationGrant grantRow(UUID subjectId, ArrayNode permissions) {
        AuthorizationGrant grant = new AuthorizationGrant();
        grant.setId(UUID.randomUUID());
        grant.setSubjectType(GrantPrincipalPathResolver.AGENT_PRINCIPAL);
        grant.setSubjectId(subjectId);
        // Mocked fixture only (the repository is a mock here, no DB CHECK): keep the legacy
        // 'default' source so the unit path under test is the one that reads it.
        grant.setSource("default");
        grant.setPermissions(permissions);
        return grant;
    }

    private boolean gateAllowsSpawn(Session session, String body) {
        return policyEngine.allowsByGrant(PolicyContext.EMPTY, "spawn_agent", body,
                session.getId().toString(), userId, workspaceId.toString(), false);
    }

    private boolean gateAllowsWrite(Session session, String body) {
        return policyEngine.allowsByGrant(PolicyContext.EMPTY, "write_file", body,
                session.getId().toString(), userId, workspaceId.toString(), false);
    }

    private Session saveAgentSession(UUID wsId, String ownerId, String title, ArrayNode cap) {
        Session session = new Session(wsId.toString(), ownerId, title);
        session.setId(UUID.randomUUID());
        session.setConfigSnapshot(objectMapper.createObjectNode());
        Session saved = sessionRepository.save(session);
        bindPrimaryParticipant(saved.getId().toString(), principalId.toString());
        sessionIds.add(saved.getId());
        return saved;
    }

    private void bindPrincipal(UUID workspace, ArrayNode cap) {
        WorkspaceAgent binding = workspaceAgentRepository.saveAndFlush(
                new WorkspaceAgent(principalId.toString(), workspace.toString(), cap));
        workspaceAgentIds.add(binding.getId());
    }

    private void setBindingCap(UUID workspace, ArrayNode cap) {
        WorkspaceAgent binding = workspaceAgentRepository.findById(
                new WorkspaceAgentId(principalId, workspace)).orElseThrow();
        binding.setPermissionsSnapshot(cap);
        workspaceAgentRepository.saveAndFlush(binding);
    }

    private UUID addGrant(String subjectType, UUID subjectId, String source,
                          String granterType, UUID granterId, ArrayNode permissions) {
        AuthorizationGrant grant = new AuthorizationGrant();
        grant.setId(UUID.randomUUID());
        grant.setSubjectType(subjectType);
        grant.setSubjectId(subjectId);
        grant.setGranterType(granterType);
        grant.setGranterId(granterId);
        grant.setSource(source);
        grant.setPermissions(permissions);
        UUID savedId = grantRepository.save(grant).getId();
        grantIds.add(savedId);
        return savedId;
    }

    private ArrayNode atoms(String... actionClasses) {
        ArrayNode permissions = objectMapper.createArrayNode();
        for (String actionClass : actionClasses) {
            var atom = objectMapper.createObjectNode();
            atom.put("actionClass", actionClass);
            permissions.add(atom);
        }
        return permissions;
    }
}


