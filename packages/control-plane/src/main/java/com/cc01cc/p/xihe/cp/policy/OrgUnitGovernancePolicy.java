package com.cc01cc.p.xihe.cp.policy;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import org.springframework.http.HttpStatus;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.function.Function;

public final class OrgUnitGovernancePolicy {
    public static final String ATOM_MANAGE_ORG_UNITS = "action:MANAGE_ORG_UNITS";
    public static final String ATOM_MANAGE_ORG_UNIT_MEMBERS = "action:MANAGE_ORG_UNIT_MEMBERS";
    public static final String ATOM_READ_ORG_UNIT_MEMBERS = "action:READ_ORG_UNIT_MEMBERS";
    private static final Set<String> GOVERNANCE_ATOMS = Set.of(
            ATOM_MANAGE_ORG_UNITS, ATOM_MANAGE_ORG_UNIT_MEMBERS, ATOM_READ_ORG_UNIT_MEMBERS);
    public static final String CODE_FORBIDDEN = "ORG_SCOPE_PRESET_FORBIDDEN";
    private OrgUnitGovernancePolicy() {
    }
    public static Set<String> governanceAtoms() {
        return GOVERNANCE_ATOMS;
    }
    public static boolean isGovernanceRole(Collection<String> roleAtomNames) {
        if (roleAtomNames == null || roleAtomNames.isEmpty()) {
            return true;
        }
        for (String atomName : roleAtomNames) {
            if (!GOVERNANCE_ATOMS.contains(AtomNames.action(atomName))) {
                return false;
            }
        }
        return true;
    }
    public static List<String> offendingAtoms(Collection<String> roleAtomNames) {
        if (roleAtomNames == null || roleAtomNames.isEmpty()) {
            return List.of();
        }
        return roleAtomNames.stream()
                .filter(atom -> !GOVERNANCE_ATOMS.contains(AtomNames.action(atom)))
                .distinct()
                .sorted()
                .toList();
    }
    public static void requireGovernanceRole(Collection<String> roleAtomNames) {
        requireGovernanceRole(null, roleAtomNames);
    }
    public static void requireGovernanceRole(String roleName, Collection<String> roleAtomNames) {
        List<String> offending = offendingAtoms(roleAtomNames);
        if (!offending.isEmpty()) {
            String subject = roleName == null || roleName.isBlank() ? "preset" : "preset '" + roleName + "'";
            throw new CpApiException(HttpStatus.CONFLICT, CODE_FORBIDDEN,
                    subject + " is not an org-unit governance preset; atom(s) outside the whitelist: "
                            + String.join(",", offending));
        }
    }
    public static <T> List<T> filterGovernanceRoles(Collection<T> bindings,
                                                    Function<T, ? extends Collection<String>> atomsOf) {
        List<T> kept = new ArrayList<>();
        if (bindings == null || bindings.isEmpty()) {
            return kept;
        }
        for (T binding : bindings) {
            if (binding == null) {
                continue;
            }
            Collection<String> atoms = atomsOf.apply(binding);
            if (atoms != null && isGovernanceRole(atoms)) {
                kept.add(binding);
            }
        }
        return kept;
    }
}
