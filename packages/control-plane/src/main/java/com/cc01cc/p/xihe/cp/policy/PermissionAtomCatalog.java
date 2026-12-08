package com.cc01cc.p.xihe.cp.policy;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import org.springframework.http.HttpStatus;

import java.util.LinkedHashMap;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * PLAN-0610 T1.2/T1.15: the permission vocabulary of the access-role model.
 *
 * <p>Two kinds of atom exist and they are <b>not</b> interchangeable:</p>
 *
 * <ul>
 *   <li><b>Action atoms (64)</b> — the {@link ToolFaceRegistry#builtinActionClasses() built-in
 *       action classes}. They are the only atoms that may be materialized into
 *       {@code grants.permissions}; {@code GrantIntersectionEvaluator.PermissionAtom} throws for
 *       anything else, so a non-action atom inside a grant would fail every evaluation closed.</li>
 *   <li><b>Capability atoms (3)</b> — {@code instance:super}, {@code instance:admin},
 *       {@code workspace:admin}. They answer "is this subject an administrator", not "may this
 *       subject perform action X on resource Y". They are resolved from the bindings at
 *       authentication time by {@link AuthzContext} and are <b>never</b> written to
 *       {@code grants} (decision #23).</li>
 * </ul>
 *
 * <p>{@code scope_class} is the SSOT of this class (a {@code grant_preset_atoms} row stores the
 * atom name only, round-2 P1). Decision #27 collapses the vocabulary to exactly two classes:</p>
 *
 * <ul>
 *   <li>{@link #SCOPE_CLASS_INSTANCE} — bindable in the instance scope only: the instance
 *       capabilities plus the atoms that act on the instance itself (accounts, roles, templates,
 *       credentials).</li>
 *   <li>{@link #SCOPE_CLASS_BOTH} — bindable in either scope. This covers the file/exec/network
 *       atoms, the workspace-management atoms ({@code MANAGE_WORKSPACE_AGENTS},
 *       {@code CREATE_SCHEDULED_TASK}, {@code MANAGE_SCHEDULED_TASK}),
 *       {@code SPAWN_AGENT} and {@code workspace:admin}: an instance-scope binding of them means
 *       "in every workspace", which is the same shape as {@code workspace:admin(both)}.</li>
 *   <li><b>SPAWN_AGENT is workspace-executable, not instance-only</b> (2026-11-04 ruling, task-25):
 *       its effect is "create a child Session/Run inside the same workspace" and the authorization
 *       path resolves the <b>session's agent principal</b> grants, not the human's. Keeping it in
 *       {@code INSTANCE_ONLY_ATOMS} blocked both the workspace binding
 *       ({@code 400 ROLE_SCOPE_MISMATCH}) and every agent principal
     *       ({@link #agentPrincipalForbiddenAtoms()} includes the instance-only set except
     *       {@code credential_use} since task-1659) — i.e. it made agent delegation impossible
     *       regardless of role. Instance-only stays for actions that act on the whole instance
     *       (accounts, roles, templates, credentials).</li>
 * </ul>
 *
 * <p>The remaining risk — an instance-level capability leaking down to one workspace — is guarded
 * by the {@code instance} class: a workspace binding that carries one is rejected at write time
 * with {@code 400 ROLE_SCOPE_MISMATCH}, never silently dropped (decision #12).</p>
 */
public final class PermissionAtomCatalog {

    public static final String SCOPE_CLASS_INSTANCE = "instance";
    public static final String SCOPE_CLASS_BOTH = "both";

    public static final String CAP_INSTANCE_SUPER = "cap:instance:super";
    public static final String CAP_INSTANCE_ADMIN = "cap:instance:admin";
    public static final String CAP_WORKSPACE_ADMIN = "cap:workspace:admin";

    /** Authority prefix contract (round-2 P1-4): {@code hasAuthority("cap:instance:admin")}. */
    public static final String AUTHORITY_PREFIX = AtomNames.CAPABILITY_PREFIX;

    /** Canonical resource pattern of a wildcard atom (mirrors the {@code permissions} shape). */
    public static final String WILDCARD = "*";

    public record Atom(String name, String scopeClass, boolean capability, String canonicalResource,
                       boolean agentPrincipalForbidden) {

        public boolean instanceOnly() {
            return SCOPE_CLASS_INSTANCE.equals(scopeClass);
        }

        /** Decision #27: instance scope accepts everything; workspace scope rejects instance-only. */
        public boolean bindableIn(String scopeType) {
            return AccessScope.INSTANCE.equals(scopeType) || !instanceOnly();
        }
    }

    /** Immutable vocabulary declarations live in {@link PermissionCatalogData}. */

    private static final Map<String, Atom> ATOMS = buildAtoms();

    /**
     * PLAN-0651 D51-30: the <b>only</b> implication chain, and it is used <b>solely</b> by
     * {@code RequesterAuthority.mayGrantCapability} (the escalation check). It is deliberately NOT
     * applied to default sets: a built-in role receives N1–N10 through explicit seeds (greppable,
     * auditable), and a custom role never inherits anything implicitly.
     */
    private static final Map<String, Set<String>> IMPLIES = Map.of(
            CAP_INSTANCE_SUPER, Set.of(CAP_INSTANCE_ADMIN, CAP_WORKSPACE_ADMIN),
            CAP_INSTANCE_ADMIN, Set.of(CAP_WORKSPACE_ADMIN));

    /** True when holding {@code holder} also satisfies {@code target} in the grant-check sense. */
    public static boolean implies(String holder, String target) {
        String canonicalHolder = AtomNames.capability(holder);
        String canonicalTarget = AtomNames.capability(target);
        return IMPLIES.getOrDefault(canonicalHolder, Set.of()).contains(canonicalTarget);
    }

    /** The capability atoms whose holding implies {@code target} (empty when none). */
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

    /** task-830: canonical resources are derived by {@link ResourceNamespaces}, not here. */
    private static String actionResource(String actionClass) {
        return ResourceNamespaces.canonicalResourceFor(actionClass);
    }

    /**
     * The action atoms, in canonical order (64). The count in this sentence is prose, not the gate:
     * {@link PolicyVocabularyCountProseTest} derives it from this collection at test time, while
     * {@code P0ManagementAtomSeedMigrationTest} and {@code SkillReadFaceTest} pin the vocabulary itself.
     */
    public static List<String> actionAtoms() {
        return PermissionCatalogData.ACTION_ATOM_NAMES.stream().map(AtomNames::action).toList();
    }

    /** The 3 capability atoms, in canonical order. */
    public static List<String> capabilityAtoms() {
        return PermissionCatalogData.CAPABILITY_ATOM_NAMES;
    }

    public static Set<String> allAtomNames() {
        return ATOMS.keySet();
    }

    /**
     * D-1935: atoms an ordinary agent holds by baseline while no human preset carries them.
     * Owners must be able to raise an inherited agent cap, so the caller-subset rule (D-160)
     * has to skip this set instead of hard-coding individual action names.
     */
    public static Set<String> agentBaselineAtoms() {
        return PermissionCatalogData.agentBaseAtoms().stream()
                .map(SystemGrantPresetCatalog.AtomRef::actionClass)
                .collect(java.util.stream.Collectors.toUnmodifiableSet());
    }

    /** The instance-only atom set of decision #27 (the write-time scope guard). */
    public static Set<String> instanceOnlyAtoms() {
        return PermissionCatalogData.INSTANCE_ONLY_ATOMS.stream().map(name -> {
            String canonical = AtomNames.action(name);
            return ATOMS.containsKey(canonical) ? canonical : AtomNames.capability(name);
        }).collect(java.util.stream.Collectors.toUnmodifiableSet());
    }

    /**
     * PLAN-0629 (user ruling 2026-11-04): action classes an <b>agent principal</b> may never be
     * granted, because the agent is a grantee and not an administrator. The rule is atom-based, not
     * role-name based, so it keeps holding when a new role is invented from those atoms.
     *
     * <p>Derived from the vocabulary, never from a role list: every capability atom (they answer
     * "is this subject an administrator"), every instance-only atom except {@code credential_use}
     * (task-1659: an agent may hold that one with an exact credential resource), plus the
     * workspace-administration atoms — an agent may be managed by a workspace owner, it must not
     * manage the workspace or other subjects.</p>
     */
    public static Set<String> agentPrincipalForbiddenAtoms() {
        // Derived from the per-atom metadata below (single source of truth): an atom joins the set
        // by carrying the flag, never by a second hand-maintained list.
        java.util.LinkedHashSet<String> forbidden = new java.util.LinkedHashSet<>();
        for (Atom atom : ATOMS.values()) {
            if (atom.agentPrincipalForbidden()) {
                forbidden.add(atom.name());
            }
        }
        return Set.copyOf(forbidden);
    }

    /** True when a role made of these atoms may be bound to an agent principal. */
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

    /** The first forbidden atom of a role, for a precise {@code detail} (never a silent refusal). */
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

    /** The canonical spelling of an atom a caller supplied, or the input when it is not an atom. */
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

    /**
     * Resolves an atom by its canonical spelling ({@code action:…} / {@code cap:…}) or by the bare
     * spelling of a <b>tool-face</b> action class, or by the bare name of a capability atom. The two
     * bare paths are the face/authority boundary (see {@link AtomNames}): the face layer and the
     * {@code hasAuthority('cap:…')} contract speak bare names, while persisted/returned atoms are
     * always canonical. A capability name must resolve here too, otherwise
     * {@code canBindToAgentPrincipal} and {@code agentPrincipalForbiddenAtoms()} would answer
     * "bindable" for {@code workspace:admin} — a silent widening, not a 400.
     */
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

    /** Rejects (never silently drops) an atom that cannot live in the given binding scope. */
    public static void requireScopeCompatible(String atomName, String scopeType) {
        Atom atom = atom(atomName);
        if (!atom.bindableIn(scopeType)) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "ROLE_SCOPE_MISMATCH",
                    "Atom " + atomName + " (scope_class=" + atom.scopeClass()
                            + ") cannot be bound in scope " + scopeType);
        }
    }

    /** Authority string for an instance-level capability: {@code cap:instance:admin}. */
    public static String authorityOf(String capability) {
        return AtomNames.capability(capability);
    }
}
