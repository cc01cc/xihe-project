package com.cc01cc.p.xihe.cp.policy;

import com.cc01cc.p.xihe.cp.policy.entity.AuthorizationGrant;
import com.cc01cc.p.xihe.cp.policy.repository.AuthorizationGrantRepository;
import tools.jackson.databind.ObjectMapper;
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

class RequesterAuthorityOrgUnitGrantsTest {
    private static final UUID USER = UUID.fromString("11111111-1111-4111-8111-111111111111");
    private static final UUID AGENT = UUID.fromString("aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa");
    private static final UUID UNIT = UUID.fromString("00000000-0000-4000-8000-0000000000a0");
    private static final UUID ROLE = UUID.fromString("22222222-2222-4222-8222-222222222221");
    private static final UUID WORKSPACE = UUID.fromString("33333333-3333-4333-8333-333333333333");
    private static final ObjectMapper JSON = new ObjectMapper();
    private RequesterAuthority authority;
    private void wire(String memberKind, UUID memberId, OrgUnitGrantExpander.RoleBindingRow... bindings) {
        AuthorizationGrantRepository scoped = mock(AuthorizationGrantRepository.class);
        when(scoped.findScopedGrants(any(), any(), any(), any()))
                .thenReturn(List.<AuthorizationGrant>of());
        OrgUnitGrantSource source = member -> new OrgUnitGrantExpander.Rows(
                List.of(new OrgUnitGrantExpander.UnitRow(UNIT, "root")),
                List.of(new OrgUnitGrantExpander.MembershipRow(memberKind, memberId, UNIT)),
                List.of(bindings));
        authority = new RequesterAuthority(scoped, new GrantIntersectionEvaluator(),
                mock(AuthzContext.class), new OrgUnitGrants(new OrgUnitGrantExpander(), source));
    }
    private static OrgUnitGrantExpander.RoleBindingRow governanceBinding(String roleName, String atom,
                                                                        String resource) {
        return new OrgUnitGrantExpander.RoleBindingRow(UNIT, ROLE, roleName, List.of(atom), permissions(atom, resource));
    }
    private static tools.jackson.databind.JsonNode permissions(String atom, String resource) {
        var array = JSON.createArrayNode();
        array.addObject().put("actionClass", atom).put("resource", resource);
        return array;
    }
    private static PolicyRequest request(String atom, String resource) {
        return new PolicyRequest(atom.toLowerCase(), List.of(atom), List.of(resource),
                ToolShape.OPAQUE, USER.toString(), null, null, null, null);
    }
    @Test
    void everyReadPointSeesTheOrgUnitGrant() {
        wire(OrgUnitGrantExpander.MEMBER_HUMAN, USER,
                governanceBinding("ORG_LEADER", ToolFaceRegistry.ACTION_MANAGE_ORG_UNITS, "*"));
        assertTrue(authority.allowsForUser(
                        request(ToolFaceRegistry.ACTION_MANAGE_ORG_UNITS, "*"), WORKSPACE),
                "site 1 allowsForUser: an org-unit governance grant must authorize");
        assertTrue(authority.actionAtoms(USER, WORKSPACE).contains(
                        com.cc01cc.p.xihe.cp.policy.AtomNames.action(
                                ToolFaceRegistry.ACTION_MANAGE_ORG_UNITS)),
                "site 2 actionAtoms: the atom must appear");
        assertEquals(Set.of(OrgUnitGrantExpander.SOURCE),
                authority.atomSources(USER, ToolFaceRegistry.ACTION_MANAGE_ORG_UNITS, WORKSPACE),
                "site 3 atomSources: the source must be org_unit, not role");
        assertTrue(authority.actionPermissions(USER, WORKSPACE).stream()
                        .anyMatch(atom -> com.cc01cc.p.xihe.cp.policy.AtomNames.action(
                                ToolFaceRegistry.ACTION_MANAGE_ORG_UNITS).equals(atom.actionClass())),
                "site 4 actionPermissions: the canonical atom row must appear");
        assertTrue(authority.holdsActionAtom(USER, ToolFaceRegistry.ACTION_MANAGE_ORG_UNITS, null),
                "holdsActionAtom delegates to site 2 — same answer");
    }
    @Test
    void everyReadPointIgnoresANonGovernanceBinding() {
        wire(OrgUnitGrantExpander.MEMBER_HUMAN, USER,
                governanceBinding("CONTENT_EDITOR", ToolFaceRegistry.ACTION_EXEC, "*"));
        assertFalse(authority.allowsForUser(request(ToolFaceRegistry.ACTION_EXEC, "*"), WORKSPACE),
                "site 1: a non-governance org-unit role must not authorize anything");
        assertTrue(authority.actionAtoms(USER, WORKSPACE).isEmpty(), "site 2");
        assertTrue(authority.atomSources(USER, ToolFaceRegistry.ACTION_EXEC, WORKSPACE).isEmpty(), "site 3");
        assertTrue(authority.actionPermissions(USER, WORKSPACE).isEmpty(), "site 4");
    }
    @Test
    void memberWithoutMembershipIsGivenNothing() {
        wire(OrgUnitGrantExpander.MEMBER_HUMAN, USER,
                governanceBinding("ORG_LEADER", ToolFaceRegistry.ACTION_MANAGE_ORG_UNITS, "*"));
        wire(OrgUnitGrantExpander.MEMBER_HUMAN,
                UUID.fromString("99999999-9999-4999-8999-999999999999"),
                governanceBinding("ORG_LEADER", ToolFaceRegistry.ACTION_MANAGE_ORG_UNITS, "*"));
        assertFalse(authority.allowsForUser(request(ToolFaceRegistry.ACTION_MANAGE_ORG_UNITS, "*"), WORKSPACE),
                "somebody else's membership must not expand for this subject");
        assertTrue(authority.actionAtoms(USER, WORKSPACE).isEmpty());
        assertTrue(authority.actionPermissions(USER, WORKSPACE).isEmpty());
    }
    @Test
    void principalVocabularyIsTranslatedOnce() {
        assertEquals(OrgUnitGrantExpander.MEMBER_HUMAN, OrgUnitGrants.memberKindOf(GrantPrincipalPathResolver.USER));
        assertEquals(OrgUnitGrantExpander.MEMBER_AGENT_PRINCIPAL,
                OrgUnitGrants.memberKindOf(GrantPrincipalPathResolver.AGENT_PRINCIPAL));
        assertEquals(null, OrgUnitGrants.memberKindOf("capability"));
        assertEquals(null, OrgUnitGrants.memberKindOf(null));
        OrgUnitGrantSource source = member -> new OrgUnitGrantExpander.Rows(
                List.of(new OrgUnitGrantExpander.UnitRow(UNIT, "root")),
                List.of(new OrgUnitGrantExpander.MembershipRow(
                        OrgUnitGrantExpander.MEMBER_AGENT_PRINCIPAL, AGENT, UNIT)),
                List.of(governanceBinding("ORG_LEADER", ToolFaceRegistry.ACTION_MANAGE_ORG_UNITS, "*")));
        OrgUnitGrants grants = new OrgUnitGrants(new OrgUnitGrantExpander(), source);
        assertEquals(1, grants.forPrincipal(GrantPrincipalPathResolver.AGENT_PRINCIPAL, AGENT).size(),
                "an agent principal expands through its own member_kind");
        assertTrue(grants.forPrincipal(GrantPrincipalPathResolver.USER, AGENT).isEmpty(),
                "the same id under the other vocabulary is not a member");
        assertTrue(grants.forPrincipal("capability", AGENT).isEmpty(),
                "an unknown vocabulary yields nothing (fewer grants, never more)");
        assertTrue(grants.forPrincipal(GrantPrincipalPathResolver.USER, null).isEmpty(),
                "no subject ⇒ nothing");
    }
}
