package com.cc01cc.p.xihe.cp.policy;

import com.cc01cc.p.xihe.cp.principal.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.policy.entity.AuthorizationGrant;
import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
import com.cc01cc.p.xihe.cp.workspace.entity.Workspace;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceAgent;
import com.cc01cc.p.xihe.cp.principal.repository.AgentPrincipalRepository;
import com.cc01cc.p.xihe.cp.policy.repository.AuthorizationGrantRepository;
import com.cc01cc.p.xihe.cp.chat.repository.ChatRunRepository;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceAgentRepository;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceRepository;
import com.cc01cc.p.xihe.cp.chat.service.SessionParticipantService;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** task-1688: the responder's member permission is an additional ceiling, never a widening. */
class GrantAuthorizationServiceSessionPermissionTest {

    private static final String USER_ID = "11111111-1111-4111-8111-111111111111";
    private static final String WORKSPACE_ID = "22222222-2222-4222-8222-222222222222";
    private static final String SESSION_ID = "33333333-3333-4333-8333-333333333333";
    private static final String PRINCIPAL_ID = "44444444-4444-4444-8444-444444444444";
    private static final String PARTICIPANT_ID = "55555555-5555-4555-8555-555555555555";
    private static final String RUN_ID = "66666666-6666-4666-8666-666666666666";
    private static final ObjectMapper JSON = new ObjectMapper();

    private SessionParticipantService participants;
    private ChatRunRepository runs;
    private AuthorizationGrantRepository grants;
    private GrantAuthorizationService service;
    private PolicyRequest request;

    @BeforeEach
    void setUp() {
        AgentPrincipalRepository principals = mock(AgentPrincipalRepository.class);
        WorkspaceAgentRepository bindings = mock(WorkspaceAgentRepository.class);
        grants = mock(AuthorizationGrantRepository.class);
        runs = mock(ChatRunRepository.class);
        WorkspaceRepository workspaces = mock(WorkspaceRepository.class);
        GrantPrincipalPathResolver paths = mock(GrantPrincipalPathResolver.class);
        SessionTemporaryGrantStore temporaryGrants = mock(SessionTemporaryGrantStore.class);
        participants = mock(SessionParticipantService.class);

        AgentPrincipal principal = mock(AgentPrincipal.class);
        when(principal.getId()).thenReturn(UUID.fromString(PRINCIPAL_ID));
        when(principal.getDisabledAt()).thenReturn(null);
        when(principals.findById(UUID.fromString(PRINCIPAL_ID))).thenReturn(Optional.of(principal));

        WorkspaceAgent binding = mock(WorkspaceAgent.class);
        var atoms = JSON.createArrayNode();
        var read = atoms.addObject();
        read.put("actionClass", "action:read");
        read.put("resource", "*");
        when(binding.getPermissionsSnapshot()).thenReturn(atoms);
        when(bindings.findById(any())).thenReturn(Optional.of(binding));

        AuthorizationGrant readGrant = mock(AuthorizationGrant.class);
        when(readGrant.getPermissions()).thenReturn(atoms);
        when(grants.findScopedGrants(any(), any(), any(), any())).thenReturn(List.of(readGrant));
        Workspace workspace = mock(Workspace.class);
        when(workspaces.findByIdAndDeletedAtIsNull(UUID.fromString(WORKSPACE_ID)))
                .thenReturn(Optional.of(workspace));
        when(paths.resolveAgent(any(), any(), any(), any(), any())).thenReturn(
                new GrantPrincipalPathResolver.AgentPath(UUID.fromString(PRINCIPAL_ID), List.of()));
        when(temporaryGrants.tokenAtoms(any(), any(), any(), any())).thenReturn(List.of());
        when(participants.responderFor(eq(UUID.fromString(SESSION_ID)), eq(null))).thenReturn(
                new SessionParticipantService.Responder(
                        UUID.fromString(PARTICIPANT_ID), "AGENT", UUID.fromString(PRINCIPAL_ID)));

        service = new GrantAuthorizationService(
                grants, runs, principals, bindings, paths, new GrantIntersectionEvaluator(), workspaces,
                mock(WorkspaceMembershipService.class), temporaryGrants, participants,
                mock(com.cc01cc.p.xihe.cp.auth.CapabilityProjectionService.class));
        request = new PolicyRequest("read_file", List.of("read"), List.of("workspace:one"),
                ToolShape.STRUCTURED, USER_ID, WORKSPACE_ID, SESSION_ID, PRINCIPAL_ID,
                PARTICIPANT_ID);
    }

    @Test
    void inheritingMemberPermissionLeavesTheLiveBaseDecisionIntact() {
        when(participants.sessionPermissionCeiling(SESSION_ID, PARTICIPANT_ID)).thenReturn(null);

        assertTrue(service.allows(request));
    }

    @Test
    void explicitMemberPermissionMustAlsoHoldTheRequestedAtom() {
        when(participants.sessionPermissionCeiling(SESSION_ID, PARTICIPANT_ID))
                .thenReturn(Set.of());
        assertFalse(service.allows(request));

        when(participants.sessionPermissionCeiling(SESSION_ID, PARTICIPANT_ID))
                .thenReturn(Set.of(new GrantIntersectionEvaluator.PermissionAtom("action:read", "*")));
        assertTrue(service.allows(request));
    }

    @Test
    void runSnapshotBeatsLivePermissionForTheSameRun() throws Exception {
        when(participants.sessionPermissionCeiling(SESSION_ID, PARTICIPANT_ID))
                .thenReturn(Set.of(new GrantIntersectionEvaluator.PermissionAtom("action:read", "*")));
        freezeMember(PRINCIPAL_ID, PARTICIPANT_ID, "[]");

        assertFalse(service.allows(request, RUN_ID));
    }

    @Test
    void runSnapshotAppliesWhenOnlyTheResponderPrincipalIsKnown() throws Exception {
        freezeMember(PRINCIPAL_ID, PARTICIPANT_ID, "[]");
        PolicyRequest mcpStyle = new PolicyRequest("read_file", List.of("read"),
                List.of("workspace:one"), ToolShape.STRUCTURED, USER_ID, WORKSPACE_ID, SESSION_ID,
                PRINCIPAL_ID, null);

        assertFalse(service.allows(mcpStyle, RUN_ID));
    }

    @Test
    void runSnapshotNullInheritsBaseInsteadOfLiveNarrowing() throws Exception {
        when(participants.sessionPermissionCeiling(SESSION_ID, PARTICIPANT_ID)).thenReturn(Set.of());
        freezeMember(PRINCIPAL_ID, PARTICIPANT_ID, null);

        assertTrue(service.allows(request, RUN_ID));
    }

    @Test
    void revokedBaseStillDeniesEvenWhenRunSnapshotPermits() throws Exception {
        when(grants.findScopedGrants(any(), any(), any(), any())).thenReturn(List.of());
        freezeMember(PRINCIPAL_ID, PARTICIPANT_ID,
                "[{\"actionClass\":\"action:read\",\"resource\":\"*\"}]");

        assertFalse(service.allows(request, RUN_ID));
    }

    private void freezeMember(String principalId, String participantId, String permissionJson)
            throws Exception {
        ChatRun run = mock(ChatRun.class);
        ObjectNode snapshot = JSON.createObjectNode();
        ArrayNode members = snapshot.putArray("members");
        ObjectNode member = members.addObject();
        member.put("participantId", participantId);
        member.put("principalId", principalId);
        if (permissionJson == null) {
            member.putNull("sessionPermission");
        } else {
            member.set("sessionPermission", JSON.readTree(permissionJson));
        }
        when(run.getPermissionSnapshot()).thenReturn(snapshot);
        when(runs.findById(UUID.fromString(RUN_ID))).thenReturn(Optional.of(run));
    }
}
