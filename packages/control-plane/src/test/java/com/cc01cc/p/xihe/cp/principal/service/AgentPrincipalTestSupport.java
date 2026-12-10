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

/**
 * PLAN-0625 task-86: one-shot dependency-graph fixtures for {@link AgentPrincipalService} tests.
 *
 * <p>Background: the preset-guard refusal test (task-83/F) hand-stacked a four-layer mock graph
 * (userExists → workspaceMember → MANAGE atom → empty grants) discovered one gate at a time.
 * That graph is identical for every test that must drive the service past its authorization
 * gates, so it lives here once.</p>
 *
 * <p>Naming follows the existing {@code chat.ChatBindingTestSupport} precedent — support classes
 * sit in the same package as their consumers, no new directory tier.</p>
 */
public final class AgentPrincipalTestSupport {

    private AgentPrincipalTestSupport() {
    }

    /**
     * D-2002: pure unit fixtures still need a real resolver, because the production constructor
     * refuses a null owner source. This keeps only the creator-active path; every other link
     * falls through to AGENT_OWNER_UNRESOLVED exactly as production does.
     */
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

    /** The single admission guard is mandatory on the production constructor; unit fixtures stub it. */
    public static com.cc01cc.p.xihe.cp.principal.service.AgentAvailabilityGuard availabilityGuard() {
        return mock(com.cc01cc.p.xihe.cp.principal.service.AgentAvailabilityGuard.class);
    }

    /** The live dependency graph plus a convenience constructor for the service under test. */
    public record Env(
            AgentPrincipalRepository principals,
            com.cc01cc.p.xihe.cp.auth.AuthService authService,
            WorkspaceService workspaceService,
            AuthorizationGrantRepository grants,
            GrantIntersectionEvaluator evaluator,
            com.cc01cc.p.xihe.cp.principal.service.AgentAvailabilityGuard availabilityGuard) {

        public AgentPrincipalService service() {
            // PLAN-0629（2026-11-04 裁定）：建 principal 总会解析默认实例角色并写角色绑定，
            // 纯 Mockito 测试必须提供角色目录桩（补齐新依赖，不是放宽校验）。
            com.cc01cc.p.xihe.cp.policy.repository.GrantPresetRepository roles =
                    mock(com.cc01cc.p.xihe.cp.policy.repository.GrantPresetRepository.class);
            com.cc01cc.p.xihe.cp.policy.entity.GrantPreset fixtureRole =
                    new com.cc01cc.p.xihe.cp.policy.entity.GrantPreset(UUID.randomUUID(), "USER", "User",
                            "test fixture role", true);
            when(roles.findByName(any())).thenReturn(java.util.Optional.of(fixtureRole));
            when(roles.findById(any())).thenReturn(java.util.Optional.of(fixtureRole));
            // D-180 锁序：默认角色改走 findByIdForUpdate 行锁（mock 直通同一夹具行）。
            when(roles.findByIdForUpdate(any())).thenReturn(java.util.Optional.of(fixtureRole));
            return new AgentPrincipalService(principals, grants, authService, workspaceService,
                    mock(com.cc01cc.p.xihe.cp.policy.GrantDefaultService.class),
                    mock(WorkspaceAgentRepository.class), evaluator,
                    mock(com.cc01cc.p.xihe.cp.audit.AuditLogger.class),
                    new ObjectMapper(), mock(AgentTemplateService.class),
                    mock(com.cc01cc.p.xihe.cp.policy.AuthzContext.class),
                    // PLAN-0629: role bindings are the permission source, not the scope field.
                    mock(com.cc01cc.p.xihe.cp.policy.repository.GrantPresetBindingRepository.class),
                    roles,
                    mock(com.cc01cc.p.xihe.cp.policy.repository.GrantPresetAtomRepository.class),
                    mock(com.cc01cc.p.xihe.cp.policy.PresetGrantMaterializer.class),
                    // PLAN-0651 T1.4: default-deny fake — a test that needs the management atom
                    // must declare it (see DeclaredAtomAuthority's coverage contract).
                    new com.cc01cc.p.xihe.cp.policy.DeclaredAtomAuthority(),
                    // D-180: unit envs pass a permissive guard mock; the guard's decisions are
                    // covered by the Spring/integration contract tests.
                    mock(com.cc01cc.p.xihe.cp.policy.GrantabilityGuard.class),
                    // D-180 锁序：unit envs pass a permissive instance-mutex mock.
                    mock(com.cc01cc.p.xihe.cp.auth.repository.InstanceOwnerRepository.class),
                    // PLAN-0773 M2-8b: no org-unit rows ⇒ the read points behave as before.
                    com.cc01cc.p.xihe.cp.policy.OrgUnitGrantsTestFixture.withoutRows(),
                    ownerResolver(), availabilityGuard,
                    mock(com.cc01cc.p.xihe.cp.calendar.CalendarIdentitySupport.class));
        }
    }

    /**
     * Every gate up to the feature under test passes: the actor is an active user, a workspace
     * member, and holds the {@code MANAGE_WORKSPACE_AGENTS} atom.
     */
    public static Env workspaceManager() {
        Env env = baseEnv();
        when(env.evaluator().union(any())).thenReturn(Set.of(
                new GrantIntersectionEvaluator.PermissionAtom("MANAGE_WORKSPACE_AGENTS", "*")));
        return env;
    }

    /**
     * A plain member: {@code requireWorkspaceAgentManagement} stops here, so tests can assert
     * management-gate behavior without the manage atom leaking in.
     */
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

    /**
     * A user-created principal — every write path stays open. V247 requires an ACTIVE human
     * owner; a caller that needs the no-owner/disabled-owner negative case must construct the
     * entity explicitly instead of using this default.
     */
    public static AgentPrincipal activeUserPrincipal(UUID ownerUserId) {
        AgentPrincipal principal = TestAgentPrincipals.newUserAgentPrincipal(ownerUserId);
        principal.setId(UUID.randomUUID());
        principal.setOrigin(AgentPrincipal.ORIGIN_USER);
        principal.setAgentOwnerUserId(java.util.Objects.requireNonNull(ownerUserId,
                "activeUserPrincipal requires an ACTIVE human owner"));
        return principal;
    }

    /** The builtin guard preset — the target of the cap-immutability refusal. */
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
