package com.cc01cc.p.xihe.cp.policy;

import java.util.LinkedHashSet;
import java.util.Set;

public final class PresetAtomExpectations {
    private PresetAtomExpectations() {
    }
    public static Set<String> declaredAtoms(String roleName) {
        Set<String> atoms = new LinkedHashSet<>();
        SystemGrantPresetCatalog.presetSeeds().stream()
                .filter(seed -> seed.name().equals(roleName))
                .findFirst()
                .orElseThrow(() -> new AssertionError("built-in role missing from the catalog: " + roleName))
                .atoms()
                .forEach(ref -> atoms.add(ref.actionClass()));
        return atoms;
    }
    public static Set<String> materializedAtoms(String roleName) {
        Set<String> atoms = new LinkedHashSet<>();
        for (String atom : declaredAtoms(roleName)) {
            if (!PermissionAtomCatalog.isCapabilityAtom(atom)) {
                atoms.add(atom);
            }
        }
        return atoms;
    }
    public static int materializedAtomCount(String roleName) {
        return materializedAtoms(roleName).size();
    }
}
