package com.cc01cc.p.xihe.cp.principal.service;

import com.cc01cc.p.xihe.cp.workspace.service.WorkspaceService;
import com.cc01cc.p.xihe.cp.support.TestAgentPrincipals;
import com.cc01cc.p.xihe.cp.principal.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.policy.GrantIntersectionEvaluator;
import com.cc01cc.p.xihe.cp.principal.repository.AgentPrincipalRepository;
import com.cc01cc.p.xihe.cp.policy.repository.AuthorizationGrantRepository;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceAgentRepository;
import tools.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

public final class AgentPrincipalTestSupport {
    private AgentPrincipalTestSupport() {
    }
    public static com.cc01cc.p.xihe.cp.principal.service.AgentOwnerResolver ownerResolver() {
        com.cc01cc.p.xihe.cp.auth.repository.UserRepository users =
                mock(com.cc01cc.p.xihe.cp.auth.repository.UserRepository.class);
        when(users.findUsableHumanById(any())).thenAnswer(invocation -> {
            com.cc01cc.p.xihe.cp.auth.entity.User user =
                    mock(com.cc01cc.p.xihe.cp.auth.entity.User.class);
            when(user.getId()).thenReturn(invocation.getArgument(0));
            return java.util.Optional.of(user);
        });
        return new com.cc01cc.p.xihe.cp.principal.service.AgentOwnerResolver(
                mock(com.cc01cc.p.xihe.cp.principal.repository.AgentPrincipalRepository.class),
                users, mock(org.springframework.jdbc.core.JdbcTemplate.class),
                mock(com.cc01cc.p.xihe.cp.auth.repository.InstanceOwnerRepository.class),
                mock(com.cc01cc.p.xihe.cp.audit.AuditLogger.class), new ObjectMapper(),
                mock(com.cc01cc.p.xihe.cp.policy.AuthzContext.class));
    }
    public static com.cc01cc.p.xihe.cp.principal.service.AgentAvailabilityGuard availabilityGuard() {
        return mock(com.cc01cc.p.xihe.cp.principal.service.AgentAvailabilityGuard.class);
    }
    public record Env(
            AgentPrincipalRepository principals,
            com.cc01cc.p.xihe.cp.auth.AuthService authService,
            WorkspaceService workspaceService,
            AuthorizationGrantRepository grants,
            GrantIntersectionEvaluator evaluator,
            com.cc01cc.p.xihe.cp.principal.service.AgentAvailabilityGuard availabilityGuard) {
        public AgentPrincipalService service() {
            com.cc01cc.p.xihe.cp.policy.repository.GrantPresetRepository roles =
                    mock(com.cc01cc.p.xihe.cp.policy.repository.GrantPresetRepository.class);
            com.cc01cc.p.xihe.cp.policy.entity.GrantPreset fixtureRole =
                    new com.cc01cc.p.xihe.cp.policy.entity.GrantPreset(UUID.randomUUID(), "USER", "User",
                            "test fixture role", true);
            when(roles.findByName(any())).thenReturn(java.util.Optional.of(fixtureRole));
            when(roles.findById(any())).thenReturn(java.util.Optional.of(fixtureRole));
            when(roles.findByIdForUpdate(any())).thenReturn(java.util.Optional.of(fixtureRole));
            return new AgentPrincipalService(principals, grants, authService, workspaceService,
                    mock(com.cc01cc.p.xihe.cp.policy.GrantDefaultService.class),
                    mock(WorkspaceAgentRepository.class), evaluator,
                    mock(com.cc01cc.p.xihe.cp.audit.AuditLogger.class),
                    new ObjectMapper(), mock(AgentTemplateService.class),
                    mock(com.cc01cc.p.xihe.cp.policy.AuthzContext.class),
                    mock(com.cc01cc.p.xihe.cp.policy.repository.GrantPresetBindingRepository.class),
                    roles,
                    mock(com.cc01cc.p.xihe.cp.policy.repository.GrantPresetAtomRepository.class),
                    mock(com.cc01cc.p.xihe.cp.policy.PresetGrantMaterializer.class),
                    new com.cc01cc.p.xihe.cp.policy.DeclaredAtomAuthority(),
                    mock(com.cc01cc.p.xihe.cp.policy.GrantabilityGuard.class),
                    mock(com.cc01cc.p.xihe.cp.auth.repository.InstanceOwnerRepository.class),
                    com.cc01cc.p.xihe.cp.policy.OrgUnitGrantsTestFixture.withoutRows(),
                    ownerResolver(), availabilityGuard,
                    mock(com.cc01cc.p.xihe.cp.calendar.CalendarIdentitySupport.class));
        }
    }
    public static Env workspaceManager() {
        Env env = baseEnv();
        when(env.evaluator().union(any())).thenReturn(Set.of(
                new GrantIntersectionEvaluator.PermissionAtom("MANAGE_WORKSPACE_AGENTS", "*")));
        return env;
    }
    public static Env workspaceMember() {
        Env env = baseEnv();
        when(env.evaluator().union(any())).thenReturn(Set.of());
        return env;
    }
    private static Env baseEnv() {
        AgentPrincipalRepository principals = mock(AgentPrincipalRepository.class);
        com.cc01cc.p.xihe.cp.auth.AuthService authService =
                mock(com.cc01cc.p.xihe.cp.auth.AuthService.class);
        when(authService.userExists(any())).thenReturn(true);
        WorkspaceService workspaceService = mock(WorkspaceService.class);
        when(workspaceService.isWorkspaceMember(any(), any())).thenReturn(true);
        AuthorizationGrantRepository grants = mock(AuthorizationGrantRepository.class);
        when(grants.findBySubjectTypeAndSubjectId(any(), any())).thenReturn(List.of());
        return new Env(principals, authService, workspaceService, grants,
                mock(GrantIntersectionEvaluator.class), availabilityGuard());
    }
    public static AgentPrincipal activeUserPrincipal(UUID ownerUserId) {
        AgentPrincipal principal = TestAgentPrincipals.newUserAgentPrincipal(ownerUserId);
        principal.setId(UUID.randomUUID());
        principal.setOrigin(AgentPrincipal.ORIGIN_USER);
        principal.setAgentOwnerUserId(java.util.Objects.requireNonNull(ownerUserId,
                "activeUserPrincipal requires an ACTIVE human owner"));
        return principal;
    }
    public static AgentPrincipal presetGuard(UUID ownerUserId) {
        AgentPrincipal principal = TestAgentPrincipals.newUserAgentPrincipal(ownerUserId);
        principal.setId(UUID.randomUUID());
        principal.setOrigin(AgentPrincipal.ORIGIN_SYSTEM_PRESET);
        principal.setPresetId("00000000-0000-4000-8000-0000000000a2");
        principal.setAgentOwnerUserId(java.util.Objects.requireNonNull(ownerUserId,
                "presetGuard requires an ACTIVE human owner"));
        return principal;
    }
}
