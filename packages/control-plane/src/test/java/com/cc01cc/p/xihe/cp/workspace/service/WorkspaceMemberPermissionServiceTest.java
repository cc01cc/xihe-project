package com.cc01cc.p.xihe.cp.workspace.service;

import com.cc01cc.p.xihe.cp.principal.service.AgentPrincipalService;
import com.cc01cc.p.xihe.cp.chat.service.ParticipantCapabilityService;
import com.cc01cc.p.xihe.cp.chat.service.SessionPermissionResolver;

import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceMemberPermissionDefault;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceRole;
import com.cc01cc.p.xihe.cp.policy.GrantIntersectionEvaluator;
import com.cc01cc.p.xihe.cp.policy.WorkspaceMembershipService;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceMemberPermissionDefaultRepository;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class WorkspaceMemberPermissionServiceTest {

    private static final String WORKSPACE = UUID.randomUUID().toString();
    private static final UUID USER = UUID.randomUUID();
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void defaultMustBeSubsetOfBaseAndSubsetIsPersistedWithAudit() {
        WorkspaceMemberPermissionDefaultRepository repository =
                mock(WorkspaceMemberPermissionDefaultRepository.class);
        ParticipantCapabilityService capability = mock(ParticipantCapabilityService.class);
        WorkspaceMembershipService memberships = mock(WorkspaceMembershipService.class);
        WorkspaceMemberService memberService = mock(WorkspaceMemberService.class);
        AgentPrincipalService agents = mock(AgentPrincipalService.class);
        AuditLogger audit = mock(AuditLogger.class);
        WorkspaceMemberPermissionService service = new WorkspaceMemberPermissionService(
                memberService, memberships, agents,
                new SessionPermissionResolver(capability, repository), repository, audit);
        when(capability.resolveParticipantCap(any(), any()))
                .thenReturn(atoms("action:read@*", "action:write@*"));
        when(memberships.roleOf(UUID.fromString(WORKSPACE), USER))
                .thenReturn(Optional.of(WorkspaceRole.EDITOR));
        when(repository.findByWorkspaceIdAndPrincipalKindAndPrincipalId(
                UUID.fromString(WORKSPACE), "HUMAN", USER)).thenReturn(Optional.empty());

        service.update(WORKSPACE, "HUMAN", USER.toString(),
                List.of(new WorkspaceMemberPermissionService.PermissionAtomInput(
                        "action:read", "*")), USER.toString());

        ArgumentCaptor<WorkspaceMemberPermissionDefault> saved =
                ArgumentCaptor.forClass(WorkspaceMemberPermissionDefault.class);
        verify(repository).save(saved.capture());
        assertEquals(1, saved.getValue().getPermission().length);
        verify(audit).recordDurableChange(USER.toString(), WORKSPACE,
                "workspace_member_permission_default_changed", "workspace_member",
                "HUMAN:" + USER, "atoms=1");

        CpApiException refused = assertThrows(CpApiException.class,
                () -> service.update(WORKSPACE, "HUMAN", USER.toString(),
                        List.of(new WorkspaceMemberPermissionService.PermissionAtomInput(
                                "action:delete", "*")), USER.toString()));
        assertEquals("WORKSPACE_MEMBER_PERMISSION_EXCEEDS_BASE", refused.getCode());
        assertEquals(List.of("action:delete@*"), refused.getExtra().get("exceedingAtoms"));
    }

    @Test
    void newSessionPermissionIsTheIntersectionOrNullWhenNoDefaultExists() {
        WorkspaceMemberPermissionDefaultRepository repository =
                mock(WorkspaceMemberPermissionDefaultRepository.class);
        ParticipantCapabilityService capability = mock(ParticipantCapabilityService.class);
        SessionPermissionResolver resolver = new SessionPermissionResolver(capability, repository);
        when(capability.resolveParticipantCap(any(), any()))
                .thenReturn(atoms("action:read@*"));

        assertNull(resolver.newSessionPermission(WORKSPACE, "HUMAN", USER),
                "no default row means inherit the live base");

        WorkspaceMemberPermissionDefault row = new WorkspaceMemberPermissionDefault(
                UUID.fromString(WORKSPACE), "HUMAN", USER,
                resolver.encode(Set.of(
                        new GrantIntersectionEvaluator.PermissionAtom("action:read", "*"),
                        new GrantIntersectionEvaluator.PermissionAtom("action:write", "*"))),
                USER);
        when(repository.findByWorkspaceIdAndPrincipalKindAndPrincipalId(
                UUID.fromString(WORKSPACE), "HUMAN", USER)).thenReturn(Optional.of(row));

        String[] stored = resolver.newSessionPermission(WORKSPACE, "HUMAN", USER);
        Set<GrantIntersectionEvaluator.PermissionAtom> decoded = resolver.decode(stored);
        assertEquals(1, decoded.size(), "the live base narrows the default");
        assertTrue(decoded.contains(
                new GrantIntersectionEvaluator.PermissionAtom("action:read", "*")));
    }

    @Test
    void viewKeepsTheStoredDefaultAndOnlyNarrowsTheResultingSessionPermission() {
        WorkspaceMemberPermissionDefaultRepository repository =
                mock(WorkspaceMemberPermissionDefaultRepository.class);
        ParticipantCapabilityService capability = mock(ParticipantCapabilityService.class);
        WorkspaceMembershipService memberships = mock(WorkspaceMembershipService.class);
        WorkspaceMemberService memberService = mock(WorkspaceMemberService.class);
        AgentPrincipalService agents = mock(AgentPrincipalService.class);
        AuditLogger audit = mock(AuditLogger.class);
        SessionPermissionResolver resolver = new SessionPermissionResolver(capability, repository);
        WorkspaceMemberPermissionService service = new WorkspaceMemberPermissionService(
                memberService, memberships, agents, resolver, repository, audit);
        when(capability.resolveParticipantCap(any(), any()))
                .thenReturn(atoms("action:read@*"));
        when(memberships.roleOf(UUID.fromString(WORKSPACE), USER))
                .thenReturn(Optional.of(WorkspaceRole.EDITOR));
        WorkspaceMemberPermissionDefault row = new WorkspaceMemberPermissionDefault(
                UUID.fromString(WORKSPACE), "HUMAN", USER,
                resolver.encode(Set.of(
                        new GrantIntersectionEvaluator.PermissionAtom("action:read", "*"),
                        new GrantIntersectionEvaluator.PermissionAtom("action:write", "*"))),
                USER);
        when(repository.findByWorkspaceIdAndPrincipalKindAndPrincipalId(
                UUID.fromString(WORKSPACE), "HUMAN", USER)).thenReturn(Optional.of(row));

        WorkspaceMemberPermissionService.MemberPermissionView view =
                service.get(WORKSPACE, "HUMAN", USER.toString(), USER.toString());

        assertEquals(2, view.workspaceDefault().size(),
                "workspaceDefault is the stored value, even after the live base narrows");
        assertEquals(1, view.sessionPermission().size(),
                "sessionPermission is the intersection a new session would receive");
        assertTrue(view.defaultConfigured());
    }

    private static ArrayNode atoms(String... values) {
        ArrayNode array = JSON.createArrayNode();
        for (String value : values) {
            int split = value.indexOf('@');
            var atom = array.addObject();
            atom.put("actionClass", value.substring(0, split));
            atom.put("resource", value.substring(split + 1));
        }
        return array;
    }
}
