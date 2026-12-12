package com.cc01cc.p.xihe.cp.policy;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import org.springframework.http.HttpStatus;
import java.util.LinkedHashMap;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;

public final class PermissionAtomCatalog {
    public static final String SCOPE_CLASS_INSTANCE = "instance";
    public static final String SCOPE_CLASS_BOTH = "both";
    public static final String CAP_INSTANCE_SUPER = "cap:instance:super";
    public static final String CAP_INSTANCE_ADMIN = "cap:instance:admin";
    public static final String CAP_WORKSPACE_ADMIN = "cap:workspace:admin";
    public static final String AUTHORITY_PREFIX = AtomNames.CAPABILITY_PREFIX;
    public static final String WILDCARD = "*";
    public record Atom(String name, String scopeClass, boolean capability, String canonicalResource,
                       boolean agentPrincipalForbidden) {
        public boolean instanceOnly() {
            return SCOPE_CLASS_INSTANCE.equals(scopeClass);
        }
        public boolean bindableIn(String scopeType) {
            return AccessScope.INSTANCE.equals(scopeType) || !instanceOnly();
        }
    }
    private static final Map<String, Atom> ATOMS = buildAtoms();
    private static final Map<String, Set<String>> IMPLIES = Map.of(
            CAP_INSTANCE_SUPER, Set.of(CAP_INSTANCE_ADMIN, CAP_WORKSPACE_ADMIN),
            CAP_INSTANCE_ADMIN, Set.of(CAP_WORKSPACE_ADMIN));
    public static boolean implies(String holder, String target) {
        String canonicalHolder = AtomNames.capability(holder);
        String canonicalTarget = AtomNames.capability(target);
        return IMPLIES.getOrDefault(canonicalHolder, Set.of()).contains(canonicalTarget);
    }
    public static Set<String> impliedHolders(String target) {
        String canonicalTarget = AtomNames.capability(target);
        return IMPLIES.entrySet().stream()
                .filter(entry -> entry.getValue().contains(canonicalTarget))
                .map(Map.Entry::getKey)
                .collect(java.util.stream.Collectors.toUnmodifiableSet());
    }
    private PermissionAtomCatalog() {
    }
    private static Map<String, Atom> buildAtoms() {
        Map<String, Atom> atoms = new LinkedHashMap<>();
        for (String name : PermissionCatalogData.ACTION_ATOM_NAMES) {
            String canonical = AtomNames.action(name);
            atoms.put(canonical, new Atom(canonical, scopeClassOfName(name), false,
                    actionResource(name), PermissionCatalogData.AGENT_FORBIDDEN_ATOMS.contains(name)));
        }
        for (String name : PermissionCatalogData.CAPABILITY_ATOM_NAMES) {
            String canonical = AtomNames.capability(name);
            atoms.put(canonical, new Atom(canonical, scopeClassOfName(canonical), true, WILDCARD,
                    PermissionCatalogData.AGENT_FORBIDDEN_ATOMS.contains(canonical)));
        }
        return Map.copyOf(atoms);
    }
    private static String scopeClassOfName(String name) {
        return PermissionCatalogData.INSTANCE_ONLY_ATOMS.contains(name)
                ? SCOPE_CLASS_INSTANCE
                : SCOPE_CLASS_BOTH;
    }
    private static String actionResource(String actionClass) {
        return ResourceNamespaces.canonicalResourceFor(actionClass);
    }
    public static List<String> actionAtoms() {
        return PermissionCatalogData.ACTION_ATOM_NAMES.stream().map(AtomNames::action).toList();
    }
    public static List<String> capabilityAtoms() {
        return PermissionCatalogData.CAPABILITY_ATOM_NAMES;
    }
    public static Set<String> allAtomNames() {
        return ATOMS.keySet();
    }
    public static Set<String> agentBaselineAtoms() {
        return PermissionCatalogData.agentBaseAtoms().stream()
                .map(SystemGrantPresetCatalog.AtomRef::actionClass)
                .collect(java.util.stream.Collectors.toUnmodifiableSet());
    }
    public static Set<String> instanceOnlyAtoms() {
        return PermissionCatalogData.INSTANCE_ONLY_ATOMS.stream().map(name -> {
            String canonical = AtomNames.action(name);
            return ATOMS.containsKey(canonical) ? canonical : AtomNames.capability(name);
        }).collect(java.util.stream.Collectors.toUnmodifiableSet());
    }
    public static Set<String> agentPrincipalForbiddenAtoms() {
        java.util.LinkedHashSet<String> forbidden = new java.util.LinkedHashSet<>();
        for (Atom atom : ATOMS.values()) {
            if (atom.agentPrincipalForbidden()) {
                forbidden.add(atom.name());
            }
        }
        return Set.copyOf(forbidden);
    }
    public static boolean canBindToAgentPrincipal(Collection<String> roleAtomNames) {
        if (roleAtomNames == null || roleAtomNames.isEmpty()) {
            return true;
        }
        Set<String> forbidden = agentPrincipalForbiddenAtoms();
        for (String atomName : roleAtomNames) {
            if (forbidden.contains(canonicalName(atomName))) {
                return false;
            }
        }
        return true;
    }
    public static String firstForbiddenAgentPrincipalAtom(Collection<String> roleAtomNames) {
        if (roleAtomNames == null) {
            return null;
        }
        Set<String> forbidden = agentPrincipalForbiddenAtoms();
        for (String atomName : roleAtomNames) {
            if (forbidden.contains(canonicalName(atomName))) {
                return atomName;
            }
        }
        return null;
    }
    private static String canonicalName(String name) {
        Atom atom = lookup(name);
        return atom == null ? name : atom.name();
    }
    public static boolean isActionAtom(String name) {
        Atom atom = lookup(name);
        return atom != null && !atom.capability();
    }
    public static boolean isCapabilityAtom(String name) {
        Atom atom = lookup(name);
        return atom != null && atom.capability();
    }
    public static Atom atom(String name) {
        Atom atom = lookup(name);
        if (atom == null) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "UNKNOWN_ACTION_CLASS",
                    "Unknown permission atom: " + name);
        }
        return atom;
    }
    private static Atom lookup(String name) {
        if (name == null) {
            return null;
        }
        Atom exact = ATOMS.get(name);
        if (exact != null) {
            return exact;
        }
        Atom action = ATOMS.get(AtomNames.action(name));
        return action != null ? action : ATOMS.get(AtomNames.capability(name));
    }
    public static String scopeClassOf(String name) {
        return atom(name).scopeClass();
    }
    public static void requireScopeCompatible(String atomName, String scopeType) {
        Atom atom = atom(atomName);
        if (!atom.bindableIn(scopeType)) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "ROLE_SCOPE_MISMATCH",
                    "Atom " + atomName + " (scope_class=" + atom.scopeClass()
                            + ") cannot be bound in scope " + scopeType);
        }
    }
    public static String authorityOf(String capability) {
        return AtomNames.capability(capability);
    }
}
