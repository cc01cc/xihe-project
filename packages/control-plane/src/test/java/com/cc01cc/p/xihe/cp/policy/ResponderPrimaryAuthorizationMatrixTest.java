package com.cc01cc.p.xihe.cp.policy;

import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.auth.AuthService;
import com.cc01cc.p.xihe.cp.auth.CapabilityProjectionService;
import com.cc01cc.p.xihe.cp.chat.ChatRunStatusReadService;
import com.cc01cc.p.xihe.cp.principal.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.policy.entity.AuthorizationGrant;
import com.cc01cc.p.xihe.cp.workspace.entity.Workspace;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceAgent;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceAgentId;
import com.cc01cc.p.xihe.cp.mcp.proxy.McpProxyResponderResolver;
import com.cc01cc.p.xihe.cp.principal.repository.AgentPrincipalRepository;
import com.cc01cc.p.xihe.cp.policy.repository.AuthorizationGrantRepository;
import com.cc01cc.p.xihe.cp.policy.repository.GrantPresetAtomRepository;
import com.cc01cc.p.xihe.cp.policy.repository.GrantPresetBindingRepository;
import com.cc01cc.p.xihe.cp.policy.repository.GrantPresetRepository;
import com.cc01cc.p.xihe.cp.auth.repository.InstanceOwnerRepository;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceAgentRepository;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceRepository;
import com.cc01cc.p.xihe.cp.principal.service.AgentPrincipalService;
import com.cc01cc.p.xihe.cp.principal.service.AgentTemplateService;
import com.cc01cc.p.xihe.cp.chat.service.ParticipantCapabilityService;
import com.cc01cc.p.xihe.cp.chat.service.SessionParticipantService;
import com.cc01cc.p.xihe.cp.chat.service.SessionReadService;
import com.cc01cc.p.xihe.cp.workspace.service.WorkspaceService;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * task-1595: the responder may only receive the intersection of its own grants and binding cap
 * with the Session PRIMARY's binding cap. The same Run identity feeds the lease cap and the tool
 * grant decision, so both sides must answer the same atom the same way.
 */
class ResponderPrimaryAuthorizationMatrixTest {

    private static final UUID USER_ID = UUID.fromString("11111111-1111-4111-8111-111111111111");
    private static final UUID WORKSPACE_ID = UUID.fromString("22222222-2222-4222-8222-222222222222");
    private static final UUID SESSION_ID = UUID.fromString("33333333-3333-4333-8333-333333333333");
    private static final UUID PRIMARY = UUID.fromString("44444444-4444-4444-8444-444444444444");
    private static final UUID PRIMARY_PARTICIPANT =
            UUID.fromString("55555555-5555-4555-8555-555555555555");
    private static final UUID RESPONDER = UUID.fromString("66666666-6666-4666-8666-666666666666");
    private static final UUID RESPONDER_PARTICIPANT =
            UUID.fromString("77777777-7777-4777-8777-777777777777");
    private static final UUID HUMAN = UUID.fromString("88888888-8888-4888-8888-888888888888");
    private static final UUID HUMAN_PARTICIPANT =
            UUID.fromString("99999999-9999-4999-8999-999999999999");
    private static final String RUN_ID = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa";

    private static final String READ = ToolFaceRegistry.ACTION_READ;
    private static final String WRITE = ToolFaceRegistry.ACTION_WRITE;
    private static final String NETWORK = ToolFaceRegistry.ACTION_NETWORK;

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    void responderAtomOutsideThePrimaryCeilingIsDenied() {
        Fixture fixture = fixture(atoms(READ, NETWORK), atoms(READ));

        assertTrue(fixture.authorization().allows(request(READ, RESPONDER, RESPONDER_PARTICIPANT)),
                "the shared atom is the non-vacuity control");
        assertFalse(fixture.authorization().allows(request(NETWORK, RESPONDER, RESPONDER_PARTICIPANT)),
                "the responder holds network, but the PRIMARY ceiling does not");
    }

    @Test
    void primaryAtomMissingFromTheResponderGrantIsDenied() {
        Fixture fixture = fixture(atoms(READ), atoms(READ, NETWORK));

        assertTrue(fixture.authorization().allows(request(READ, RESPONDER, RESPONDER_PARTICIPANT)),
                "both principals hold read");
        assertFalse(fixture.authorization().allows(request(NETWORK, RESPONDER, RESPONDER_PARTICIPANT)),
                "the PRIMARY holds network, but the responder grant does not");
    }

    @Test
    void atomHeldByBothTheResponderAndThePrimaryIsAllowed() {
        Fixture fixture = fixture(atoms(READ, WRITE), atoms(READ, WRITE));

        assertTrue(fixture.authorization().allows(request(WRITE, RESPONDER, RESPONDER_PARTICIPANT)),
                "write is present in both sides of the intersection");
    }

    @Test
    void humanOrNonAgentResponderCannotBorrowThePrimaryAgentGrant() {
        Fixture fixture = fixture(atoms(READ), atoms(READ), HUMAN, HUMAN_PARTICIPANT, false);

        assertFalse(fixture.authorization().allows(request(READ, HUMAN, HUMAN_PARTICIPANT)),
                "a HUMAN principal id has no AgentPrincipal and must not inherit the PRIMARY agent grant");
    }

    @Test
    void leaseCapAndGrantDecisionAgreeForTheSameRunAndAtom() {
        Fixture fixture = fixture(atoms(READ, NETWORK), atoms(READ));
        String resolvedResponder = fixture.responderResolver().resolve(RUN_ID).orElseThrow();
        assertEquals(RESPONDER.toString(), resolvedResponder,
                "both evaluations start from the run's own responder stamp");

        SessionParticipantService.Responder responder = new SessionParticipantService.Responder(
                RESPONDER_PARTICIPANT, "AGENT", UUID.fromString(resolvedResponder));
        SessionParticipantService.Responder primary = new SessionParticipantService.Responder(
                PRIMARY_PARTICIPANT, "AGENT", PRIMARY);
        JsonNode responderCap = fixture.capabilities().resolveParticipantCap(responder, WORKSPACE_ID);
        JsonNode primaryCap = fixture.capabilities().resolveParticipantCap(primary, WORKSPACE_ID);
        assertTrue(containsAtom(responderCap, READ), "the responder cap carries the shared atom");
        assertTrue(containsAtom(primaryCap, READ), "the PRIMARY cap carries the shared atom");
        JsonNode leaseCap = fixture.capabilities().intersectCapWithCeiling(responderCap, primaryCap);

        for (String atom : List.of(READ, NETWORK)) {
            boolean leaseAllows = containsAtom(leaseCap, atom);
            boolean grantAllows = fixture.authorization().allows(
                    request(atom, UUID.fromString(resolvedResponder), RESPONDER_PARTICIPANT));
            assertEquals(leaseAllows, grantAllows,
                    "same Run, same responder, same PRIMARY ceiling for " + atom);
        }
        assertTrue(containsAtom(leaseCap, READ), "the shared read atom remains in the lease cap");
        assertFalse(containsAtom(leaseCap, NETWORK), "the PRIMARY ceiling removes network from the lease cap");
    }

    private Fixture fixture(ArrayNode responderCap, ArrayNode primaryCap) {
        return fixture(responderCap, primaryCap, RESPONDER, RESPONDER_PARTICIPANT, true);
    }

    private Fixture fixture(ArrayNode responderCap, ArrayNode primaryCap,
                            UUID responderPrincipal, UUID responderParticipant,
                            boolean responderIsAgent) {
        WorkspaceRepository workspaces = mock(WorkspaceRepository.class);
        when(workspaces.findByIdAndDeletedAtIsNull(WORKSPACE_ID)).thenReturn(Optional.of(workspace()));

        WorkspaceAgentRepository bindings = mock(WorkspaceAgentRepository.class);
        when(bindings.findById(new WorkspaceAgentId(RESPONDER, WORKSPACE_ID)))
                .thenReturn(Optional.of(binding(RESPONDER, responderCap)));
        when(bindings.findById(new WorkspaceAgentId(PRIMARY, WORKSPACE_ID)))
                .thenReturn(Optional.of(binding(PRIMARY, primaryCap)));

        AgentPrincipalRepository principals = mock(AgentPrincipalRepository.class);
        when(principals.findById(responderPrincipal)).thenReturn(responderIsAgent
                ? Optional.of(principal(responderPrincipal)) : Optional.empty());
        when(principals.findById(PRIMARY)).thenReturn(Optional.of(principal(PRIMARY)));

        AuthorizationGrantRepository grants = mock(AuthorizationGrantRepository.class);
        when(grants.findScopedGrants(eq(GrantPrincipalPathResolver.AGENT_PRINCIPAL),
                eq(RESPONDER), any(), eq(WORKSPACE_ID)))
                .thenReturn(List.of(grant(responderCap)));
        when(grants.findScopedGrants(eq(GrantPrincipalPathResolver.AGENT_PRINCIPAL),
                eq(PRIMARY), any(), eq(WORKSPACE_ID)))
                .thenReturn(List.of(grant(primaryCap)));

        SessionReadService.SessionPathView leaf = new SessionReadService.SessionPathView(
                SESSION_ID, USER_ID.toString(), WORKSPACE_ID.toString(), PRIMARY.toString(),
                null, null, null, null);
        GrantPrincipalPathResolver paths = mock(GrantPrincipalPathResolver.class);
        when(paths.resolveAgent(USER_ID.toString(), WORKSPACE_ID.toString(), SESSION_ID.toString(),
                responderPrincipal.toString(), responderParticipant.toString()))
                .thenReturn(new GrantPrincipalPathResolver.AgentPath(
                        responderPrincipal, List.of(leaf)));

        SessionParticipantService participants = mock(SessionParticipantService.class);
        when(participants.responderFor(SESSION_ID, null)).thenReturn(
                new SessionParticipantService.Responder(PRIMARY_PARTICIPANT, "AGENT", PRIMARY));
        when(participants.sessionPermissionCeiling(SESSION_ID.toString(),
                responderParticipant.toString())).thenReturn(null);

        GrantAuthorizationService authorization = new GrantAuthorizationService(
                grants, mock(com.cc01cc.p.xihe.cp.chat.repository.ChatRunRepository.class),
                principals, bindings, paths, new GrantIntersectionEvaluator(), workspaces,
                mock(WorkspaceMembershipService.class), mock(SessionTemporaryGrantStore.class),
                participants, mock(CapabilityProjectionService.class));

        ParticipantCapabilityService capabilities = new ParticipantCapabilityService(
                new StubCapAgentPrincipalService(responderCap, primaryCap),
                mock(CapabilityProjectionService.class));

        ChatRunStatusReadService runs = mock(ChatRunStatusReadService.class);
        when(runs.agentPrincipalIdByRunId(RUN_ID)).thenReturn(Optional.of(RESPONDER));
        return new Fixture(authorization, capabilities, new McpProxyResponderResolver(runs));
    }

    /** Supplies the two already-computed participant caps; the intersection under test stays real. */
    private final class StubCapAgentPrincipalService extends AgentPrincipalService {
        private final java.util.Map<UUID, JsonNode> caps;

        private StubCapAgentPrincipalService(JsonNode responderCap, JsonNode primaryCap) {
            super(mock(AgentPrincipalRepository.class), mock(AuthorizationGrantRepository.class),
                    mock(AuthService.class), mock(WorkspaceService.class),
                    mock(GrantDefaultService.class), mock(WorkspaceAgentRepository.class),
                    new GrantIntersectionEvaluator(), mock(AuditLogger.class), objectMapper,
                    mock(AgentTemplateService.class), mock(AuthzContext.class),
                    mock(GrantPresetBindingRepository.class), mock(GrantPresetRepository.class),
                    mock(GrantPresetAtomRepository.class), mock(PresetGrantMaterializer.class),
                    mock(RequesterAuthority.class), mock(GrantabilityGuard.class),
                    mock(InstanceOwnerRepository.class), mock(OrgUnitGrants.class),
                    mock(com.cc01cc.p.xihe.cp.principal.service.AgentOwnerResolver.class),
                    mock(com.cc01cc.p.xihe.cp.principal.service.AgentAvailabilityGuard.class),
                    mock(com.cc01cc.p.xihe.cp.calendar.CalendarIdentitySupport.class));
            this.caps = java.util.Map.of(RESPONDER, responderCap, PRIMARY, primaryCap);
        }

        @Override
        public JsonNode resolveCapFor(UUID principalId, UUID workspaceId) {
            return caps.getOrDefault(principalId, objectMapper.createArrayNode());
        }
    }

    private PolicyRequest request(String actionClass, UUID responderPrincipal, UUID responderParticipant) {
        return new PolicyRequest("write_file", List.of(actionClass), List.of("src/main.java"),
                ToolShape.STRUCTURED, USER_ID.toString(), WORKSPACE_ID.toString(),
                SESSION_ID.toString(), responderPrincipal.toString(), responderParticipant.toString());
    }

    private Workspace workspace() {
        Workspace workspace = new Workspace();
        workspace.setId(WORKSPACE_ID);
        return workspace;
    }

    private WorkspaceAgent binding(UUID principalId, ArrayNode cap) {
        return new WorkspaceAgent(principalId.toString(), WORKSPACE_ID.toString(), cap);
    }

    private static AgentPrincipal principal(UUID id) {
        AgentPrincipal principal = new AgentPrincipal();
        principal.setId(id);
        return principal;
    }

    private AuthorizationGrant grant(ArrayNode permissions) {
        AuthorizationGrant grant = new AuthorizationGrant();
        grant.setId(UUID.randomUUID());
        grant.setSubjectType(GrantPrincipalPathResolver.AGENT_PRINCIPAL);
        grant.setSource(GrantSources.ASSIGNED);
        grant.setPermissions(permissions);
        return grant;
    }

    private ArrayNode atoms(String... actionClasses) {
        ArrayNode permissions = objectMapper.createArrayNode();
        for (String actionClass : actionClasses) {
            ObjectNode atom = objectMapper.createObjectNode();
            atom.put("actionClass", actionClass);
            atom.put("resource", "*");
            permissions.add(atom);
        }
        return permissions;
    }

    private static boolean containsAtom(JsonNode cap, String actionClass) {
        for (JsonNode atom : cap) {
            if (actionClass.equals(AtomNames.bare(atom.path("actionClass").asText()))) {
                return true;
            }
        }
        return false;
    }

    private record Fixture(GrantAuthorizationService authorization,
                           ParticipantCapabilityService capabilities,
                           McpProxyResponderResolver responderResolver) {}
}
