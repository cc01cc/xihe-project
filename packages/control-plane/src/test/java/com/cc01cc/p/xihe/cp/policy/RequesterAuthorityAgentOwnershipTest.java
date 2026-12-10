package com.cc01cc.p.xihe.cp.policy;

import com.cc01cc.p.xihe.cp.principal.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.principal.repository.AgentPrincipalRepository;
import com.cc01cc.p.xihe.cp.policy.repository.AuthorizationGrantRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * D-2002 / task-1855: ownership is a field-derived grant, not a role row.
 *
 * <p>The proof has three parts: the owner receives the concrete {@code agent:<id>} atoms,
 * ownership of Agent A never answers for Agent B, and the transfer/break-glass atoms are not
 * silently handed to every owner. Agents themselves stay forbidden from all eight atoms;
 * {@code AGENT_OWNER_TRANSFER}/{@code BREAK_GLASS} remain SUPER_ADMIN-only through the seeded
 * mirror, which is why they are absent from the field-derived set here.</p>
 */
class RequesterAuthorityAgentOwnershipTest {

    private static final UUID OWNER = UUID.randomUUID();
    private static final UUID OTHER_USER = UUID.randomUUID();
    private static final UUID AGENT_A = UUID.randomUUID();
    private static final UUID AGENT_B = UUID.randomUUID();

    private RequesterAuthority authority;

    @BeforeEach
    void setUp() {
        AuthorizationGrantRepository grants = mock(AuthorizationGrantRepository.class);
        when(grants.findScopedGrants(any(), any(), any(), any())).thenReturn(List.of());
        AgentPrincipalRepository principals = mock(AgentPrincipalRepository.class);
        when(principals.findByAgentOwnerUserId(OWNER)).thenReturn(List.of(principal(AGENT_A, OWNER)));
        when(principals.findByAgentOwnerUserId(OTHER_USER))
                .thenReturn(List.of(principal(AGENT_B, OTHER_USER)));
        authority = new RequesterAuthority(grants, new GrantIntersectionEvaluator(),
                mock(AuthzContext.class), OrgUnitGrantsTestFixture.withoutRows(), principals);
    }

    @Test
    void ownerDerivesOnlyTheThreeConcreteGovernanceAtoms() {
        String resource = ResourceNamespaces.agentResource(AGENT_A);
        Set<GrantIntersectionEvaluator.PermissionAtom> rows = authority.actionPermissions(OWNER, null);

        assertEquals(Set.of(
                new GrantIntersectionEvaluator.PermissionAtom(
                        ToolFaceRegistry.ACTION_AGENT_OWNER_READ, resource),
                new GrantIntersectionEvaluator.PermissionAtom(
                        ToolFaceRegistry.ACTION_AGENT_OWNER_CONFIGURE, resource),
                new GrantIntersectionEvaluator.PermissionAtom(
                        ToolFaceRegistry.ACTION_AGENT_OWNER_STOP, resource)
        ), rows, "ownership must materialize exactly three concrete atoms");

        assertTrue(authority.holdsActionAtom(OWNER, ToolFaceRegistry.ACTION_AGENT_OWNER_READ,
                resource, null));
        assertTrue(authority.holdsActionAtom(OWNER, ToolFaceRegistry.ACTION_AGENT_OWNER_CONFIGURE,
                resource, null));
        assertTrue(authority.holdsActionAtom(OWNER, ToolFaceRegistry.ACTION_AGENT_OWNER_STOP,
                resource, null));

        assertFalse(authority.holdsActionAtom(OWNER, ToolFaceRegistry.ACTION_AGENT_OWNER_TRANSFER,
                resource, null), "transfer stays SUPER_ADMIN-only");
        assertFalse(authority.holdsActionAtom(OWNER, ToolFaceRegistry.ACTION_AGENT_OWNER_BREAK_GLASS,
                resource, null), "break-glass stays SUPER_ADMIN-only");
    }

    @Test
    void ownershipOfOneAgentNeverAnswersForAnother() {
        assertFalse(authority.holdsActionAtom(OWNER, ToolFaceRegistry.ACTION_AGENT_OWNER_READ,
                ResourceNamespaces.agentResource(AGENT_B), null));
        assertFalse(authority.holdsActionAtom(OTHER_USER, ToolFaceRegistry.ACTION_AGENT_OWNER_READ,
                ResourceNamespaces.agentResource(AGENT_A), null));
        assertFalse(authority.holdsActionAtom(UUID.randomUUID(),
                ToolFaceRegistry.ACTION_AGENT_OWNER_READ,
                ResourceNamespaces.agentResource(AGENT_A), null));
    }

    @Test
    void allOwnerAtomsRemainForbiddenToAgentPrincipals() {
        Set<String> forbidden = PermissionCatalogData.AGENT_FORBIDDEN_ATOMS;
        assertTrue(forbidden.containsAll(Set.of(
                ToolFaceRegistry.ACTION_AGENT_OWNER_READ,
                ToolFaceRegistry.ACTION_AGENT_GOVERNANCE_READ,
                ToolFaceRegistry.ACTION_AGENT_OWNER_CONFIGURE,
                ToolFaceRegistry.ACTION_AGENT_CONFIGURE,
                ToolFaceRegistry.ACTION_AGENT_OWNER_STOP,
                ToolFaceRegistry.ACTION_AGENT_LIFECYCLE_MANAGE,
                ToolFaceRegistry.ACTION_AGENT_OWNER_TRANSFER,
                ToolFaceRegistry.ACTION_AGENT_OWNER_BREAK_GLASS
        )), "an Agent may never hold its own governance atoms");
    }

    private static AgentPrincipal principal(UUID id, UUID owner) {
        AgentPrincipal principal = new AgentPrincipal();
        principal.setId(id);
        principal.setAgentOwnerUserId(owner);
        return principal;
    }
}
