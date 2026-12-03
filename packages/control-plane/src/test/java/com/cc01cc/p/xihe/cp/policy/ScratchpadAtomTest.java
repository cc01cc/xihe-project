package com.cc01cc.p.xihe.cp.policy;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ScratchpadAtomTest {

    private static Set<String> atomsOf(String roleName) {
        return PermissionCatalogData.presetSeeds().stream()
                .filter(seed -> seed.name().equals(roleName))
                .findFirst()
                .orElseThrow()
                .atoms().stream()
                .map(SystemGrantPresetCatalog.AtomRef::actionClass)
                .collect(Collectors.toSet());
    }

    @Test
    void selfManageIsSharedByHumanAndAgentDefaults() {
        String selfManage = AtomNames.action(ToolFaceRegistry.ACTION_SCRATCHPAD_SELF_MANAGE);
        assertTrue(PermissionAtomCatalog.isActionAtom(selfManage));
        assertEquals(PermissionAtomCatalog.SCOPE_CLASS_BOTH,
                PermissionAtomCatalog.atom(selfManage).scopeClass());
        for (String role : List.of(SystemGrantPresetCatalog.USER, SystemGrantPresetCatalog.ADMIN,
                SystemGrantPresetCatalog.SUPER_ADMIN, SystemGrantPresetCatalog.AGENT_USER)) {
            assertTrue(atomsOf(role).contains(selfManage), role);
        }
        assertTrue(PermissionAtomCatalog.canBindToAgentPrincipal(List.of(selfManage)));
    }

    @Test
    void adminReadIsBreakGlassOnlyAndNeverAgentBindable() {
        String adminRead = AtomNames.action(ToolFaceRegistry.ACTION_SCRATCHPAD_ADMIN_READ);
        assertTrue(PermissionAtomCatalog.isActionAtom(adminRead));
        assertEquals(PermissionAtomCatalog.SCOPE_CLASS_INSTANCE,
                PermissionAtomCatalog.atom(adminRead).scopeClass());
        assertTrue(atomsOf(SystemGrantPresetCatalog.SUPER_ADMIN).contains(adminRead));
        assertFalse(atomsOf(SystemGrantPresetCatalog.ADMIN).contains(adminRead));
        assertFalse(atomsOf(SystemGrantPresetCatalog.USER).contains(adminRead));
        assertFalse(PermissionAtomCatalog.canBindToAgentPrincipal(List.of(adminRead)));
    }
}
