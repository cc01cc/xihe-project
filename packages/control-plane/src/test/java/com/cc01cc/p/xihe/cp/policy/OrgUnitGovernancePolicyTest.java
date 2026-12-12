package com.cc01cc.p.xihe.cp.policy;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OrgUnitGovernancePolicyTest {
    private static final List<String> ORG_LEADER_ATOMS = List.of(
            OrgUnitGovernancePolicy.ATOM_MANAGE_ORG_UNITS,
            OrgUnitGovernancePolicy.ATOM_MANAGE_ORG_UNIT_MEMBERS,
            OrgUnitGovernancePolicy.ATOM_READ_ORG_UNIT_MEMBERS);
    @Test
    void pureGovernanceRoleIsAccepted() {
        assertTrue(OrgUnitGovernancePolicy.isGovernanceRole(ORG_LEADER_ATOMS));
        assertEquals(List.of(), OrgUnitGovernancePolicy.offendingAtoms(ORG_LEADER_ATOMS));
        OrgUnitGovernancePolicy.requireGovernanceRole(ORG_LEADER_ATOMS);
    }
    @Test
    void subsetOfWhitelistIsAccepted() {
        assertTrue(OrgUnitGovernancePolicy.isGovernanceRole(
                List.of(OrgUnitGovernancePolicy.ATOM_READ_ORG_UNIT_MEMBERS)));
    }
    @Test
    void roleWithNonGovernanceAtomIsRefusedWith409() {
        List<String> atoms = List.of(OrgUnitGovernancePolicy.ATOM_READ_ORG_UNIT_MEMBERS,
                ToolFaceRegistry.ACTION_EXEC);
        assertFalse(OrgUnitGovernancePolicy.isGovernanceRole(atoms));
        assertEquals(List.of(ToolFaceRegistry.ACTION_EXEC),
                OrgUnitGovernancePolicy.offendingAtoms(atoms));
        CpApiException refused = assertThrows(CpApiException.class,
                () -> OrgUnitGovernancePolicy.requireGovernanceRole(atoms));
        assertEquals(HttpStatus.CONFLICT, refused.getStatus());
        assertEquals(OrgUnitGovernancePolicy.CODE_FORBIDDEN, refused.getCode());
        assertTrue(refused.getMessage().contains(ToolFaceRegistry.ACTION_EXEC),
                "the refusal must name the offending atom, not just say no: "
                        + refused.getMessage());
    }
    @Test
    void roleCarryingCatalogWorkspaceAtomIsRefused() {
        List<String> atoms = List.of(OrgUnitGovernancePolicy.ATOM_MANAGE_ORG_UNIT_MEMBERS,
                ToolFaceRegistry.ACTION_WRITE_WORKSPACE_CONTENT);
        assertFalse(OrgUnitGovernancePolicy.isGovernanceRole(atoms));
        assertThrows(CpApiException.class,
                () -> OrgUnitGovernancePolicy.requireGovernanceRole(atoms));
    }
    private record Binding(String role, List<String> atoms) {
    }
    @Test
    void evaluationSideDropsIllegalBindingThatBypassedTheWriteSide() {
        List<Binding> rowsReachingTheEvaluator = new ArrayList<>();
        rowsReachingTheEvaluator.add(new Binding("ORG_LEADER", ORG_LEADER_ATOMS));
        rowsReachingTheEvaluator.add(new Binding("WS_EDITOR_SMELL",
                List.of(OrgUnitGovernancePolicy.ATOM_READ_ORG_UNIT_MEMBERS, ToolFaceRegistry.ACTION_EXEC)));
        List<Binding> effective = OrgUnitGovernancePolicy.filterGovernanceRoles(
                rowsReachingTheEvaluator, Binding::atoms);
        assertEquals(1, effective.size());
        assertEquals("ORG_LEADER", effective.get(0).role());
    }
    @Test
    void evaluationSideDropsBindingWithUnresolvedAtoms() {
        List<Binding> rows = List.of(new Binding("UNKNOWN", null),
                new Binding("ORG_LEADER", ORG_LEADER_ATOMS));
        List<Binding> effective = OrgUnitGovernancePolicy.filterGovernanceRoles(rows, Binding::atoms);
        assertEquals(1, effective.size());
        assertEquals("ORG_LEADER", effective.get(0).role());
    }
    @Test
    void emptyRoleIsGovernanceRoleVacuously() {
        assertTrue(OrgUnitGovernancePolicy.isGovernanceRole(List.of()));
        assertTrue(OrgUnitGovernancePolicy.isGovernanceRole(null));
    }
    @Test
    void governanceAtomsAreCataloguedAndTheWhitelistAnswers() {
        for (String atom : OrgUnitGovernancePolicy.governanceAtoms()) {
            assertTrue(PermissionAtomCatalog.allAtomNames().contains(atom), atom);
            assertTrue(PermissionAtomCatalog.isActionAtom(atom), atom + " must be an action atom");
            assertTrue(ToolFaceRegistry.builtinActionClasses().stream()
                            .map(AtomNames::action).toList().contains(atom),
                    atom + " must be in the evaluator vocabulary (PresetGrantMaterializer throws otherwise)");
            assertFalse(orgUnitAtomLabel(atom).isBlank(), atom + " needs a display label");
            assertTrue(PermissionAtomCatalog.agentPrincipalForbiddenAtoms().contains(atom),
                    atom + " must stay outside the agent face");
        }
        assertTrue(OrgUnitGovernancePolicy.isGovernanceRole(
                List.copyOf(OrgUnitGovernancePolicy.governanceAtoms())));
        assertFalse(OrgUnitGovernancePolicy.isGovernanceRole(List.of(
                OrgUnitGovernancePolicy.ATOM_MANAGE_ORG_UNITS, ToolFaceRegistry.ACTION_EXEC)));
    }
    private static String orgUnitAtomLabel(String atom) {
        return PermissionAtomLabels.label(atom, PermissionAtomLabels.DEFAULT_LOCALE);
    }
    @Test
    void whitelistHasExactlyThreeAtoms() {
        Collection<String> atoms = OrgUnitGovernancePolicy.governanceAtoms();
        assertEquals(3, atoms.size());
    }
}
