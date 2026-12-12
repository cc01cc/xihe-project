package com.cc01cc.p.xihe.cp.policy;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.TenantContext;
import com.cc01cc.p.xihe.cp.policy.entity.PolicyRuleEntity;
import com.cc01cc.p.xihe.cp.policy.repository.PolicyRuleRepository;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

/**
 * The approval storage write path ({@code create}) and the domain dictionary ({@code domains}):
 * the list/conflicts/delete administration surface does not exist, and no rule row adjudicates
 * anything.
 */
class PolicyRuleServiceTest {

    private final PolicyRuleRepository repository = mock(PolicyRuleRepository.class);
    private final PolicyRevision policyRevision = mock(PolicyRevision.class);
    private final RequesterAuthority requesterAuthority = mock(RequesterAuthority.class);
    private final PolicyRuleService service = new PolicyRuleService(repository, policyRevision, requesterAuthority);

    @AfterEach
    void clearTenant() {
        TenantContext.clear();
    }

    private static PolicyRuleEntity rule(String layer, String owner, String actionClass, String resource,
                                         String effect, boolean locked) {
        return new PolicyRuleEntity(UUID.randomUUID(), layer, owner, actionClass, resource, effect, 0, locked, "tester");
    }

    private static PolicyRuleService.RuleInput input(String actionClass, String resource, String effect,
                                                    Boolean locked) {
        return new PolicyRuleService.RuleInput(actionClass, resource, effect, 0, locked);
    }

    @Test
    void instanceLayerRequiresAdmin() {
        assertThrows(CpApiException.class, () -> service.create("instance", "u1", "ws1", false,
                input("exec", "*", "deny", false)));
        assertNotNull(service.create("instance", "u1", "ws1", true, input("exec", "*", "deny", true)));
    }

    @Test
    void userAndWorkspaceLayersBindToCallerIdentity() {
        TenantContext.setWorkspaceRole("OWNER");
        when(repository.save(any(PolicyRuleEntity.class))).thenAnswer(inv -> inv.getArgument(0));

        assertEquals("u1", service.create("user", "u1", "ws1", false, input("read", "*", "allow", false)).ownerId());
        assertEquals("ws1", service.create("workspace", "u1", "ws1", false, input("read", "*", "allow", false)).ownerId());
        assertThrows(CpApiException.class, () -> service.create("workspace", "u1", null, false,
                input("read", "*", "allow", false)));
    }

    /**
     * The instance-admin bypass is the instance-scope management atom. A caller with no
     * workspace role (matrix S1 "non-member") but the instance N9 row keeps the bypass; the role face
     * is now {@code WorkspaceRole.canManage} (OWNER-only) — see {@link #workspaceLayerCreateRequiresWorkspaceOwner}.
     */
    @Test
    void instancePolicyAtomIsTheWorkspaceLayerBypass() {
        java.util.UUID actor = java.util.UUID.randomUUID();
        TenantContext.clear();
        when(requesterAuthority.holdsActionAtom(actor,
                ToolFaceRegistry.ACTION_MANAGE_WORKSPACE_POLICY, null)).thenReturn(true);
        when(repository.save(any(PolicyRuleEntity.class))).thenAnswer(inv -> inv.getArgument(0));

        assertEquals("ws1", service.create("workspace", actor.toString(), "ws1", false,
                input("read", "*", "allow", false)).ownerId());
    }

    @Test
    void userLayerCreateWithoutUserContextAnswersForbidden() {
        // The user-layer guard is an invariant fuse (a caller is always known
        // when @PreAuthorize passes). It answers 403 FORBIDDEN — never the 401 that clients treat as
        // session expiry — and the detail text is preserved.
        TenantContext.clear();
        CpApiException error = assertThrows(CpApiException.class,
                () -> service.create("user", null, "ws1", false, input("read", "*", "allow", false)));
        assertEquals(HttpStatus.FORBIDDEN, error.getStatus());
        assertEquals("FORBIDDEN", error.getCode());
        assertEquals("User context is required", error.getMessage());
    }

    @Test
    void lockedRulesMustBeTightening() {
        assertThrows(CpApiException.class, () -> service.create("instance", "u1", "ws1", true,
                input("exec", "*", "allow", true)));
        assertThrows(CpApiException.class, () -> service.create("instance", "u1", null, false,
                input("exec", "*", "deny", true)));
    }

    @Test
    void rejectsInvalidEffectAndBlankFields() {
        assertThrows(CpApiException.class, () -> service.create("user", "u1", "ws1", false,
                input("exec", "*", "yolo", false)));
        assertThrows(CpApiException.class, () -> service.create("user", "u1", "ws1", false,
                input("  ", "*", "allow", false)));
    }

    @Test
    void domainViewPicksHighestConfiguredLayer() {
        when(repository.findByLayerAndOwnerIdIsNullOrderByCreatedAtAscIdAsc("instance"))
                .thenReturn(List.of(rule("instance", null, "exec", "git push *", "deny", true)));
        when(repository.findByLayerAndOwnerIdOrderByCreatedAtAscIdAsc("user", "u1"))
                .thenReturn(List.of(rule("user", "u1", "read", "*", "allow", false)));
        when(repository.findByLayerAndOwnerIdOrderByCreatedAtAscIdAsc("workspace", "ws1"))
                .thenReturn(List.of(rule("workspace", "ws1", "exec", "pnpm test *", "allow", false)));

        List<PolicyRuleService.DomainView> domains = service.domains("u1", "ws1");

        PolicyRuleService.DomainView exec = domains.stream()
                .filter(view -> "exec".equals(view.actionClass())).findFirst().orElseThrow();
        assertEquals("workspace", exec.effectiveLayer());
        PolicyRuleService.DomainView read = domains.stream()
                .filter(view -> "read".equals(view.actionClass())).findFirst().orElseThrow();
        assertEquals("user", read.effectiveLayer());
    }

    /**
     * The workspace-layer write is narrowed to {@code canManage} — only a workspace OWNER writes
     * workspace-layer rules. Every non-owner role (VIEWER/EDITOR/ADMIN/MEMBER — the latter two
     * canonicalise to EDITOR) is refused 403 with the OWNER-named message; OWNER passes.
     */
    @Test
    void workspaceLayerCreateRequiresWorkspaceOwner() {
        when(repository.save(any(PolicyRuleEntity.class))).thenAnswer(inv -> inv.getArgument(0));

        for (String nonOwner : List.of("VIEWER", "EDITOR", "ADMIN", "MEMBER")) {
            TenantContext.setWorkspaceRole(nonOwner);
            CpApiException error = assertThrows(CpApiException.class,
                    () -> service.create("workspace", "u1", "ws1", false, input("read", "*", "allow", false)),
                    "role " + nonOwner + " must not write workspace-layer rules");
            assertEquals(HttpStatus.FORBIDDEN, error.getStatus());
            assertEquals("FORBIDDEN", error.getCode());
            assertEquals("workspace-layer rules require workspace OWNER", error.getMessage());
        }

        TenantContext.setWorkspaceRole("OWNER");
        assertNotNull(service.create("workspace", "u1", "ws1", false, input("read", "*", "allow", false)));
    }
}
