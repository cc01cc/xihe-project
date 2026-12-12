package com.cc01cc.p.xihe.cp.principal.service;

import com.cc01cc.p.xihe.cp.workspace.service.WorkspaceService;

import com.cc01cc.p.xihe.cp.support.TestAgentPrincipals;
import com.cc01cc.p.xihe.cp.principal.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.policy.GrantIntersectionEvaluator;
import com.cc01cc.p.xihe.cp.policy.HookAdvisorRegistry;
import com.cc01cc.p.xihe.cp.principal.repository.AgentPrincipalRepository;
import com.cc01cc.p.xihe.cp.policy.repository.AuthorizationGrantRepository;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceAgentRepository;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Template-hook propagation without the approval-guard preset.
 *
 * <p>The create path still treats a template's hooks document as the default subscription, but a
 * template no longer confers {@code SYSTEM_PRESET} provenance by itself. The retired guard preset
 * is gone; the generic advice channel stays and is checked here.</p>
 *
 * <p>This class hands the service a given snapshot ({@code resolveForCreation} is mocked), so it
 * covers the consumer side only. The real resolver chain is asserted in
 * {@link AgentPrincipalHooksHttpTest#templateHooksReachTheDatabaseThroughTheRealResolver}.</p>
 */
class GuardTemplatePropagationTest {

    private static final String GUARD_TEMPLATE_ID = "00000000-0000-4000-8000-0000000000a2";

    private AgentPrincipalRepository principals;
    private AgentTemplateService templates;
    private WorkspaceAgentRepository bindings;
    private AgentPrincipalService service;
    private com.cc01cc.p.xihe.cp.policy.repository.GrantPresetRepository roles;

    @BeforeEach
    void setUp() {
        // The single create path is still context-aware; declare the context this unit test simulates.
        com.cc01cc.p.xihe.cp.config.TenantContext.setUserId(UUID.randomUUID().toString());
        com.cc01cc.p.xihe.cp.config.TenantContext.setWorkspaceId(UUID.randomUUID().toString());
        com.cc01cc.p.xihe.cp.config.TenantContext.setWorkspaceSource("test");
        principals = mock(AgentPrincipalRepository.class);
        roles = mock(com.cc01cc.p.xihe.cp.policy.repository.GrantPresetRepository.class);
        AuthorizationGrantRepository grants = mock(AuthorizationGrantRepository.class);
        com.cc01cc.p.xihe.cp.auth.AuthService authService = mock(com.cc01cc.p.xihe.cp.auth.AuthService.class);
        when(authService.userExists(any())).thenReturn(true);
        WorkspaceService workspaceService = mock(WorkspaceService.class);
        when(workspaceService.isWorkspaceMember(any(), any())).thenReturn(true);
        GrantIntersectionEvaluator evaluator = mock(GrantIntersectionEvaluator.class);
        when(evaluator.union(any())).thenReturn(Set.of(
                new GrantIntersectionEvaluator.PermissionAtom("MANAGE_WORKSPACE_AGENTS", "*")));
        // The authorization gate itself is covered elsewhere; here the subject is template propagation.
        when(evaluator.allows(any(), any())).thenReturn(true);
        templates = mock(AgentTemplateService.class);
        bindings = mock(WorkspaceAgentRepository.class);

        service = new AgentPrincipalService(principals, grants, authService, workspaceService,
                mock(com.cc01cc.p.xihe.cp.policy.GrantDefaultService.class),
                bindings, evaluator,
                mock(com.cc01cc.p.xihe.cp.audit.AuditLogger.class),
                new ObjectMapper(), templates,
                mock(com.cc01cc.p.xihe.cp.policy.AuthzContext.class),
                // Role bindings are the permission source, not a scope field.
                mock(com.cc01cc.p.xihe.cp.policy.repository.GrantPresetBindingRepository.class),
                roles,
                    mock(com.cc01cc.p.xihe.cp.policy.repository.GrantPresetAtomRepository.class),
                mock(com.cc01cc.p.xihe.cp.policy.PresetGrantMaterializer.class),
                // Creating a principal goes through the shared `RequesterAuthority.allowsForUser`
                // kernel, not a service-inline evaluator. The creation gate declares
                // MANAGE_WORKSPACE_AGENTS only, and the real atom path stays covered by the four
                // real-context contract tests.
                new com.cc01cc.p.xihe.cp.policy.DeclaredAtomAuthority(
                        "MANAGE_WORKSPACE_AGENTS", "MANAGE_AGENT_PRINCIPALS"),
                // The subset guard is a Spring bean; unit envs pass a permissive mock (the
                // guard's own decisions are covered by Spring/integration tests).
                mock(com.cc01cc.p.xihe.cp.policy.GrantabilityGuard.class),
                // Lock order: unit envs pass a permissive instance-mutex mock.
                mock(com.cc01cc.p.xihe.cp.auth.repository.InstanceOwnerRepository.class),
                // No org-unit rows: the read points answer exactly as without org-unit grants.
                com.cc01cc.p.xihe.cp.policy.OrgUnitGrantsTestFixture.withoutRows(),
                com.cc01cc.p.xihe.cp.principal.service.AgentPrincipalTestSupport.ownerResolver(),
                com.cc01cc.p.xihe.cp.principal.service.AgentPrincipalTestSupport.availabilityGuard(),
                mock(com.cc01cc.p.xihe.cp.calendar.CalendarIdentitySupport.class));
        // Creating a principal always resolves the default instance role and writes the role binding,
        // so a pure Mockito test must stub the role catalog — a new dependency, not a relaxation.
        // The default role is validated (name → id) before the write, so BOTH catalog lookups
        // must resolve the same fixture row.
        com.cc01cc.p.xihe.cp.policy.entity.GrantPreset defaultFixtureRole =
                new com.cc01cc.p.xihe.cp.policy.entity.GrantPreset(
                        UUID.randomUUID(), "USER", "User", "fixture role", true);
        when(roles.findByName(any())).thenReturn(java.util.Optional.of(defaultFixtureRole));
        when(roles.findById(any())).thenReturn(java.util.Optional.of(defaultFixtureRole));
        when(roles.findByIdForUpdate(any())).thenReturn(java.util.Optional.of(defaultFixtureRole));

        when(principals.saveAndFlush(any())).thenAnswer(invocation -> {
            AgentPrincipal saved = invocation.getArgument(0);
            if (saved.getId() == null) {
                saved.setId(UUID.randomUUID());
            }
            if (saved.getCreatedAt() == null) {
                saved.setCreatedAt(java.time.Instant.now());
            }
            return saved;
        });
    }

    @org.junit.jupiter.api.AfterEach
    void clearTenantContext() {
        com.cc01cc.p.xihe.cp.config.TenantContext.clear();
    }

    private ObjectNode guardSnapshot(boolean withHooks) {
        ObjectNode snapshot = new ObjectMapper().createObjectNode();
        snapshot.put("templateId", GUARD_TEMPLATE_ID);
        snapshot.put("name", "守卫 Guard");
        snapshot.putArray("permissions");
        if (withHooks) {
            ObjectNode hooks = snapshot.putObject("hooks");
            ObjectNode entry = hooks.withArray("advisors").addObject();
            entry.put("kind", "context-guard");
            entry.withArray("on").add("approval.requested");
        }
        return snapshot;
    }

    @Test
    void theOrdinaryFaceNoLongerCreatesTheRetiredPresetWithSystemProvenance() {
        when(templates.resolveForCreation(any(), any(), any()))
                .thenReturn(new AgentTemplateService.ResolvedTemplate("instance", guardSnapshot(true)));
        String actor = UUID.randomUUID().toString();

        AgentPrincipal principal = service.createPrincipalFromTemplate(actor, "Guard", GUARD_TEMPLATE_ID,
                null, null, null, null, null, null, null);

        assertEquals(AgentPrincipal.ORIGIN_USER, principal.getOrigin(),
                "the retired template id is not a preset-provenance path");
        assertNull(principal.getPresetId());
    }

    @Test
    void theCreateKernelStoresPresetProvenance() {
        String actor = UUID.randomUUID().toString();

        AgentPrincipal principal = service.createPrincipal(actor, "Guard", GUARD_TEMPLATE_ID,
                guardSnapshot(true), null, null, null, guardSnapshot(true).path("hooks"),
                AgentPrincipal.ORIGIN_SYSTEM_PRESET, GUARD_TEMPLATE_ID, null,
                com.cc01cc.p.xihe.cp.policy.ToolFaceRegistry.ACTION_MANAGE_AGENT_PRINCIPALS);

        assertEquals(AgentPrincipal.ORIGIN_SYSTEM_PRESET, principal.getOrigin(),
                "the builtin preset template marks the row as a preset guard");
        assertEquals(GUARD_TEMPLATE_ID, principal.getPresetId());
        assertEquals("context-guard", principal.getHooks().path("advisors").get(0).path("kind").asText(),
                "D25-09: the template is the declaration source of the subscription");
        assertEquals(HookAdvisorRegistry.ACTION_APPROVAL_REQUESTED,
                principal.getHooks().path("advisors").get(0).path("on").get(0).asText());
    }

    @Test
    void givenAResolvedSnapshotTheCallersHooksOverrideTheTemplateSubscription() throws Exception {
        // The override branch is exercised on a USER-layer template; preset provenance is separate.
        // exercised on a USER-layer template (same create path, same precedence rule).
        when(templates.resolveForCreation(any(), any(), any()))
                .thenReturn(new AgentTemplateService.ResolvedTemplate("user", guardSnapshot(true)));
        String actor = UUID.randomUUID().toString();
        tools.jackson.databind.JsonNode override = new ObjectMapper().readTree(
                "{\"advisors\":[{\"kind\":\"lint\",\"on\":[\"approval.requested\"]}]}");

        AgentPrincipal principal = service.createPrincipalFromTemplate(actor, "Guard", GUARD_TEMPLATE_ID,
                null, null, null, override, null, null, null);

        assertEquals(AgentPrincipal.ORIGIN_USER, principal.getOrigin(),
                "a user-layer template never produces a preset guard");
        assertEquals("lint", principal.getHooks().path("advisors").get(0).path("kind").asText(),
                "an explicit request subscription overrides the template default (template remains the fallback)");
    }

    @Test
    void whenTheCallerPassesNoSubscriptionsTheTemplateDefaultIsStored() {
        // The other half of the same precedence rule: the template's own hooks document IS the default.
        when(templates.resolveForCreation(any(), any(), any()))
                .thenReturn(new AgentTemplateService.ResolvedTemplate("user", guardSnapshot(true)));
        String actor = UUID.randomUUID().toString();

        AgentPrincipal principal = service.createPrincipalFromTemplate(actor, "Guard", GUARD_TEMPLATE_ID,
                null, null, null, null, null, null, null);

        assertEquals("context-guard", principal.getHooks().path("advisors").get(0).path("kind").asText(),
                "D25-09: the template is the declaration source of the subscription");
        assertEquals(HookAdvisorRegistry.ACTION_APPROVAL_REQUESTED,
                principal.getHooks().path("advisors").get(0).path("on").get(0).asText());
    }

    @Test
    void givenAStoredRowTheServiceListViewCarriesTheGenericSubscription() throws Exception {
        // The UI subscription row lights up only if the list projection
        // carries the subscription, so the projection is asserted on a real principal row.
        UUID workspaceId = UUID.randomUUID();
        AgentPrincipal principal = TestAgentPrincipals.newPresetGuardPrincipal(
                UUID.randomUUID(), GUARD_TEMPLATE_ID);
        principal.setId(UUID.randomUUID());
        principal.setName("守卫 Guard");
        principal.setCreatedAt(java.time.Instant.now());
        principal.setHooks(new ObjectMapper().readTree(
                "{\"advisors\":[{\"kind\":\"lint\",\"on\":[\"approval.requested\"]}]}"));
        com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceAgent binding =
                new com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceAgent(principal.getId().toString(),
                        workspaceId.toString(), new ObjectMapper().createArrayNode());
        when(bindings.findByIdWorkspaceId(workspaceId)).thenReturn(java.util.List.of(binding));
        when(principals.findById(principal.getId())).thenReturn(java.util.Optional.of(principal));

        java.util.List<AgentPrincipalService.WorkspaceAgentView> views =
                service.listWorkspaceAgents(UUID.randomUUID().toString(), workspaceId);

        assertEquals(1, views.size());
        assertEquals("lint", views.get(0).hooks().path("advisors").get(0).path("kind").asText(),
                "the subscription is visible on the workspace-agent read surface");
    }

    @Test
    void userAuthoredTemplateStaysAUserPrincipalWithoutSubscriptions() {
        when(templates.resolveForCreation(any(), any(), any()))
                .thenReturn(new AgentTemplateService.ResolvedTemplate("user", guardSnapshot(false)));
        String actor = UUID.randomUUID().toString();

        AgentPrincipal principal = service.createPrincipalFromTemplate(actor, "MyAgent", GUARD_TEMPLATE_ID,
                null, null, null, null, null, null, null);

        assertEquals(AgentPrincipal.ORIGIN_USER, principal.getOrigin(),
                "a user template remains a USER principal");
        assertNull(principal.getPresetId());
        org.junit.jupiter.api.Assertions.assertNull(principal.getHooks());
    }
}
