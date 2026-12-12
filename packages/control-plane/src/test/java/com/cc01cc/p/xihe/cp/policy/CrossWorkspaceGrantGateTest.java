package com.cc01cc.p.xihe.cp.policy;

import com.cc01cc.p.xihe.cp.support.TestAgentPrincipals;
import com.cc01cc.p.xihe.cp.integration.WorkspaceFixture;
import com.cc01cc.p.xihe.cp.AbstractIntegrationTest;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.policy.entity.GrantPreset;
import com.cc01cc.p.xihe.cp.policy.entity.GrantPresetBinding;
import com.cc01cc.p.xihe.cp.policy.entity.GrantPresetAtom;
import com.cc01cc.p.xihe.cp.principal.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.policy.entity.AuthorizationGrant;
import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.workspace.entity.Workspace;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceAgent;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceRole;
import com.cc01cc.p.xihe.cp.policy.repository.GrantPresetBindingRepository;
import com.cc01cc.p.xihe.cp.policy.repository.GrantPresetAtomRepository;
import com.cc01cc.p.xihe.cp.policy.repository.GrantPresetRepository;
import com.cc01cc.p.xihe.cp.principal.repository.AgentPrincipalRepository;
import com.cc01cc.p.xihe.cp.policy.repository.AuthorizationGrantRepository;
import com.cc01cc.p.xihe.cp.auth.repository.UserRepository;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceAgentRepository;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceRepository;
import com.cc01cc.p.xihe.cp.scheduled.ScheduledTaskApiService;
import com.cc01cc.p.xihe.cp.scheduled.ScheduledTaskRepository;
import com.cc01cc.p.xihe.cp.principal.service.AgentPrincipalService;
import tools.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.PageRequest;
import java.util.List;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CrossWorkspaceGrantGateTest extends AbstractIntegrationTest {
    private static final String REFUSED_CODE = "FORBIDDEN";
    @Autowired private UserRepository userRepository;
    @Autowired private WorkspaceRepository workspaceRepository;
    @Autowired private WorkspaceFixture workspaceFixture;
    @Autowired private GrantPresetRepository accessRoleRepository;
    @Autowired private GrantPresetAtomRepository permissionRepository;
    @Autowired private GrantPresetBindingRepository bindingRepository;
    @Autowired private AuthorizationGrantRepository grantRepository;
    @Autowired private AgentPrincipalRepository agentPrincipalRepository;
    @Autowired private WorkspaceAgentRepository workspaceAgentRepository;
    @Autowired private PresetGrantMaterializer materializer;
    @Autowired private AgentPrincipalService agentPrincipalService;
    @Autowired private ScheduledTaskApiService scheduledTaskApiService;
    @Autowired private ScheduledTaskRepository scheduledTaskRepository;
    @Autowired private ObjectMapper objectMapper;
    @Test
    void workspaceOwnerInADoesNotManageAgentsOfB() {
        Fixture fixture = fixture("agents");
        UUID principalId = principalBoundTo(fixture.userId(), fixture.workspaceA());
        grantPrincipalAtom(principalId, fixture.userId(), ToolFaceRegistry.ACTION_READ);
        WorkspaceAgent updated = agentPrincipalService.setWorkspaceCap(fixture.userId().toString(),
                fixture.workspaceA(), principalId, atoms("read"));
        assertEquals(1, updated.getPermissionsSnapshot().size(),
                "WS_OWNER really can set the workspace-A agent cap it is allowed to set");
        assertEquals(ToolFaceRegistry.ACTION_READ,
                com.cc01cc.p.xihe.cp.policy.AtomNames.bare(
                        updated.getPermissionsSnapshot().get(0).get("actionClass").asText()));
        CpApiException refusal = assertThrows(CpApiException.class,
                () -> agentPrincipalService.setWorkspaceCap(fixture.userId().toString(),
                        fixture.workspaceB(), principalId, atoms("read")));
        assertEquals(REFUSED_CODE, refusal.getCode(),
                "the workspace-A MANAGE_WORKSPACE_AGENTS atom must not authorize workspace B");
    }
    @Test
    void workspaceOwnerInADoesNotCreateScheduledTasksInB() {
        Fixture fixture = fixture("scheduled");
        bindAtomInWorkspace(fixture.userId(), fixture.workspaceA(),
                ToolFaceRegistry.ACTION_CREATE_SCHEDULED_TASK);
        ScheduledTaskApiService.CreateRequest request = new ScheduledTaskApiService.CreateRequest(
                "delay_once", null, "UTC", "job_dispatch", null, null,
                new tools.jackson.databind.ObjectMapper().createObjectNode()
                        .put("command", "echo gate-positive-control"),
                java.time.Instant.now().plusSeconds(600).toString(), null, null);
        ScheduledTaskApiService.TaskView created = scheduledTaskApiService.create(
                fixture.workspaceA().toString(), fixture.userId().toString(), request);
        assertNotNull(created.id(), "WS_OWNER-in-A really can create a scheduled task in A");
        assertEquals(1, scheduledTaskRepository.findByWorkspaceIdOrderByCreatedAtDesc(
                fixture.workspaceA(), PageRequest.of(0, 10)).size(),
                "the task was persisted in workspace A");
        CpApiException inB = assertThrows(CpApiException.class,
                () -> scheduledTaskApiService.create(fixture.workspaceB().toString(),
                        fixture.userId().toString(), request));
        assertEquals(ToolFaceRegistry.ACTION_CREATE_SCHEDULED_TASK + " grant is required",
                inB.getMessage(),
                "the workspace-A CREATE_SCHEDULED_TASK atom must not authorize workspace B");
        assertEquals(REFUSED_CODE, inB.getCode());
        assertTrue(scheduledTaskRepository.findByWorkspaceIdOrderByCreatedAtDesc(
                fixture.workspaceB(), PageRequest.of(0, 10)).isEmpty(),
                "nothing was written into workspace B");
    }
    @Test
    void scopedRowsAreVisibleInSqlSoTheFixIsProvable() {
        Fixture fixture = fixture("sql");
        workspaceFixture.bindWorkspaceRole(fixture.workspaceA(), fixture.userId(), WorkspaceRole.OWNER);
        materializer.materializeSubject("user", fixture.userId(), fixture.userId(), null);
        List<AuthorizationGrant> inA = grantRepository.findScopedGrants("user", fixture.userId(),
                GrantSources.EVALUATION_SOURCES, fixture.workspaceA());
        List<AuthorizationGrant> inB = grantRepository.findScopedGrants("user", fixture.userId(),
                GrantSources.EVALUATION_SOURCES, fixture.workspaceB());
        assertTrue(inA.stream().anyMatch(row -> ToolFaceRegistry.ACTION_MANAGE_WORKSPACE_AGENTS
                        .equals(com.cc01cc.p.xihe.cp.policy.AtomNames.bare(
                                row.getPermissions().get(0).get("actionClass").asText()))),
                "workspace A sees the materialized agent-management atom");
        assertFalse(inB.stream().anyMatch(row -> ToolFaceRegistry.ACTION_MANAGE_WORKSPACE_AGENTS
                        .equals(com.cc01cc.p.xihe.cp.policy.AtomNames.bare(
                                row.getPermissions().get(0).get("actionClass").asText()))),
                "workspace B sees no agent-management row (only its own WS_VIEWER read)");
        java.util.Set<String> viewerAtoms = PresetAtomExpectations.materializedAtoms(
                SystemGrantPresetCatalog.WS_VIEWER);
        assertTrue(inB.stream().allMatch(row -> viewerAtoms.contains(
                        row.getPermissions().get(0).get("actionClass").asText())),
                "everything workspace B sees comes from its own WS_VIEWER binding: " + viewerAtoms);
    }
    private record Fixture(UUID userId, UUID workspaceA, UUID workspaceB) {
    }
    private Fixture fixture(String tag) {
        User user = userRepository.save(new User("gate-" + tag + "-" + UUID.randomUUID() + "@test.local",
                "hash", "Gate " + tag));
        String owner = user.getId().toString();
        Workspace workspaceA = workspaceFixture.createOwnedWorkspace("gate-" + tag + "-a", owner);
        Workspace workspaceB = workspaceFixture.createOwnedWorkspace("gate-" + tag + "-b", owner);
        workspaceFixture.bindWorkspaceRole(workspaceA.getId().toString(), owner, WorkspaceRole.OWNER);
        workspaceFixture.bindWorkspaceRole(workspaceB.getId().toString(), owner, WorkspaceRole.VIEWER);
        materializer.materializeSubject("user", user.getId(), user.getId(), null);
        assertFalse(grantRepository.findScopedGrants("user", user.getId(),
                GrantSources.EVALUATION_SOURCES, workspaceB.getId()).stream()
                .anyMatch(row -> ToolFaceRegistry.ACTION_MANAGE_WORKSPACE_AGENTS
                        .equals(com.cc01cc.p.xihe.cp.policy.AtomNames.bare(
                                row.getPermissions().get(0).get("actionClass").asText()))),
                "precondition: workspace B holds no agent-management atom");
        return new Fixture(user.getId(), workspaceA.getId(), workspaceB.getId());
    }
    private void bindAtomInWorkspace(UUID userId, UUID workspaceId, String actionClass) {
        UUID roleId = UUID.randomUUID();
        String roleSuffix = actionClass.toUpperCase(java.util.Locale.ROOT).replaceAll("[^A-Z0-9_]", "_");
        String roleToken = roleId.toString().replace("-", "").substring(0, 8).toUpperCase(java.util.Locale.ROOT);
        accessRoleRepository.save(new GrantPreset(roleId, "GATE_" + roleSuffix + "_" + roleToken,
                "Gate test role", "test-only role carrying one 'both' atom", false));
        permissionRepository.save(new GrantPresetAtom(roleId, actionClass,
                PermissionAtomCatalog.WILDCARD));
        bindingRepository.save(new GrantPresetBinding(roleId, "user", userId,
                AccessScope.WORKSPACE, workspaceId, userId));
        materializer.materializeSubject("user", userId, userId, null);
    }
    private UUID principalBoundTo(UUID userId, UUID workspaceId) {
        AgentPrincipal principal = TestAgentPrincipals.newUserAgentPrincipal(userId);
        principal.setName("gate-principal");
        principal.setCreatedByUserId(userId.toString());
        principal.setTemplateSnapshot(objectMapper.createObjectNode());
        UUID principalId = agentPrincipalRepository.saveAndFlush(principal).getId();
        workspaceAgentRepository.saveAndFlush(
                new WorkspaceAgent(principalId.toString(), workspaceId.toString(), atoms()));
        return principalId;
    }
    private void grantPrincipalAtom(UUID principalId, UUID granterId, String actionClass) {
        AuthorizationGrant grant = new AuthorizationGrant();
        grant.setId(UUID.randomUUID());
        grant.setSubjectType("agent_principal");
        grant.setSubjectId(principalId);
        grant.setGranterType("user");
        grant.setGranterId(granterId);
        grant.setSource(GrantSources.TEMPLATE);
        grant.setScopeType(AccessScope.INSTANCE);
        grant.setReadState("read");
        grant.setPermissions(atoms(actionClass));
        grantRepository.saveAndFlush(grant);
    }
    private tools.jackson.databind.node.ArrayNode atoms(String... actionClasses) {
        tools.jackson.databind.node.ArrayNode array = objectMapper.createArrayNode();
        for (String actionClass : actionClasses) {
            array.addObject().put("actionClass", actionClass);
        }
        return array;
    }
}
