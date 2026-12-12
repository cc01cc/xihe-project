package com.cc01cc.p.xihe.cp.policy;

import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.DbLockTimeout;
import com.cc01cc.p.xihe.cp.policy.entity.GrantPreset;
import com.cc01cc.p.xihe.cp.policy.entity.GrantPresetAtom;
import com.cc01cc.p.xihe.cp.policy.entity.AuthorizationGrant;
import com.cc01cc.p.xihe.cp.policy.repository.GrantPresetBindingRepository;
import com.cc01cc.p.xihe.cp.policy.repository.GrantPresetAtomRepository;
import com.cc01cc.p.xihe.cp.policy.repository.GrantPresetRepository;
import com.cc01cc.p.xihe.cp.auth.repository.InstanceOwnerRepository;
import com.cc01cc.p.xihe.cp.auth.repository.UserRepository;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class BindingAdminServiceTest {
    @Mock
    private GrantPresetRepository roles;
    @Mock
    private GrantPresetAtomRepository permissions;
    @Mock
    private GrantPresetBindingRepository bindings;
    @Mock
    private UserRepository users;
    @Mock
    private WorkspaceRepository workspaces;
    @Mock
    private InstanceOwnerRepository owners;
    @Mock
    private PresetGrantMaterializer materializer;
    @Mock
    private RequesterAuthority requester;
    @Mock
    private AuditLogger audit;
    @Mock
    private DbLockTimeout dbLockTimeout;
    @Mock
    private GrantabilityGuard grantability;
    @InjectMocks
    private BindingAdminService service;
    private static final UUID ROLE_ID = UUID.fromString("33333333-3333-4333-8333-333333333331");
    private static final UUID OTHER_ROLE_ID = UUID.fromString("33333333-3333-4333-8333-333333333332");
    private static final UUID USER_ID = UUID.fromString("11111111-1111-4111-8111-111111111111");
    private static final UUID UNIT_ID = UUID.fromString("44444444-4444-4444-8444-444444444441");
    private static GrantPreset role(UUID id, String name) {
        return new GrantPreset(id, name, name, "", false);
    }
    private void stubRole(UUID roleId, String roleName, String... atomNames) {
        when(roles.findAllById(any())).thenReturn(List.of(role(roleId, roleName)));
        when(permissions.findByIdRoleIdIn(any())).thenReturn(
                List.of(atomNames).stream()
                        .map(atom -> new GrantPresetAtom(roleId, atom, "*"))
                        .toList());
    }
    @Test
    void orgBindingWithContentAtomIs409() {
        stubRole(ROLE_ID, "CONTENT_EDITOR",
                OrgUnitGovernancePolicy.ATOM_READ_ORG_UNIT_MEMBERS, ToolFaceRegistry.ACTION_EXEC);
        CpApiException refused = assertThrows(CpApiException.class,
                () -> service.requireOrgUnitRoleBindingsAreGovernance(Set.of(ROLE_ID)));
        assertEquals(HttpStatus.CONFLICT, refused.getStatus(),
                "the write side answers 409, the same status the card requires");
        assertEquals(OrgUnitGovernancePolicy.CODE_FORBIDDEN, refused.getCode());
        assertTrue(refused.getMessage().contains("CONTENT_EDITOR"),
                "the refusal must name the role: " + refused.getMessage());
        assertTrue(refused.getMessage().contains(ToolFaceRegistry.ACTION_EXEC),
                "the refusal must name the offending atom: " + refused.getMessage());
        verifyNoInteractions(bindings, materializer, audit);
    }
    @Test
    void governanceRolePassesTheGate() {
        stubRole(ROLE_ID, "ORG_LEADER",
                OrgUnitGovernancePolicy.ATOM_MANAGE_ORG_UNITS,
                OrgUnitGovernancePolicy.ATOM_MANAGE_ORG_UNIT_MEMBERS,
                OrgUnitGovernancePolicy.ATOM_READ_ORG_UNIT_MEMBERS);
        service.requireOrgUnitRoleBindingsAreGovernance(Set.of(ROLE_ID));
        verifyNoInteractions(bindings, materializer, audit);
    }
    @Test
    void unknownRoleFailsClosed() {
        when(roles.findAllById(any())).thenReturn(List.of());
        when(permissions.findByIdRoleIdIn(any())).thenReturn(List.of());
        CpApiException refused = assertThrows(CpApiException.class,
                () -> service.requireOrgUnitRoleBindingsAreGovernance(Set.of(OTHER_ROLE_ID)));
        assertEquals(HttpStatus.NOT_FOUND, refused.getStatus());
        assertEquals("ROLE_NOT_FOUND", refused.getCode());
    }
    @Test
    void writeSideAndEvaluationSideAgreeOnEveryAtomSet() {
        OrgUnitGrantExpander expander = new OrgUnitGrantExpander();
        List<List<String>> cases = List.of(
                List.of(OrgUnitGovernancePolicy.ATOM_MANAGE_ORG_UNITS),
                List.of(OrgUnitGovernancePolicy.ATOM_READ_ORG_UNIT_MEMBERS,
                        ToolFaceRegistry.ACTION_WRITE_WORKSPACE_CONTENT),
                List.of(ToolFaceRegistry.ACTION_EXEC),
                List.of());
        for (List<String> atoms : cases) {
            GrantPresetRepository caseRoles = mock(GrantPresetRepository.class);
            GrantPresetAtomRepository casePermissions = mock(GrantPresetAtomRepository.class);
            when(caseRoles.findAllById(any())).thenReturn(List.of(role(ROLE_ID, "ROLE_UNDER_TEST")));
            when(casePermissions.findByIdRoleIdIn(any())).thenReturn(atoms.stream()
                    .map(atom -> new GrantPresetAtom(ROLE_ID, atom, "*"))
                    .toList());
            BindingAdminService caseService = new BindingAdminService(caseRoles, casePermissions,
                    mock(GrantPresetBindingRepository.class), mock(UserRepository.class),
                    mock(WorkspaceRepository.class), mock(InstanceOwnerRepository.class),
                    mock(PresetGrantMaterializer.class), mock(RequesterAuthority.class),
                    mock(AuditLogger.class), mock(DbLockTimeout.class), mock(GrantabilityGuard.class));
            boolean writeAccepted;
            try {
                caseService.requireOrgUnitRoleBindingsAreGovernance(Set.of(ROLE_ID));
                writeAccepted = true;
            } catch (CpApiException refused) {
                writeAccepted = false;
            }
            List<AuthorizationGrant> expanded = expander.expand(
                    new OrgUnitGrantExpander.MemberRef(OrgUnitGrantExpander.MEMBER_HUMAN, USER_ID),
                    new OrgUnitGrantExpander.Rows(
                            List.of(new OrgUnitGrantExpander.UnitRow(UNIT_ID, "root")),
                            List.of(new OrgUnitGrantExpander.MembershipRow(
                                    OrgUnitGrantExpander.MEMBER_HUMAN, USER_ID, UNIT_ID)),
                            List.of(new OrgUnitGrantExpander.RoleBindingRow(
                                    UNIT_ID, ROLE_ID, "ROLE_UNDER_TEST", atoms, null))));
            assertEquals(writeAccepted, expanded.size() == 1,
                    "write gate and evaluation side must agree on the atom set " + atoms);
        }
    }
}
