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
 *   <li><b>Action atoms (50)</b> — the {@link ToolFaceRegistry#builtinActionClasses() built-in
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
 *       {@link #INSTANCE_ONLY_ATOMS} blocked both the workspace binding
 *       ({@code 400 ROLE_SCOPE_MISMATCH}) and every agent principal
 *       ({@link #agentPrincipalForbiddenAtoms()} includes the instance-only set) — i.e. it made
 *       agent delegation impossible regardless of role. Instance-only stays for actions that act on
 *       the whole instance (accounts, roles, templates, credentials).</li>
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

    /**
     * PLAN-0651 M2 (Lead ruling 2026-11-05): the <b>one</b> source of truth for "an agent principal
     * may never hold this atom" — instance-domain administration, credentials, account/template/role
     * and principal management, the three capability atoms, and the workspace-management faces.
     *
     * <p>The rule in one sentence: <b>instance-domain things are off limits to an agent; workspace
     * things are decided by the workspace owner through roles.</b> That is why N5–N9
     * ({@code MANAGE_SKILL_LIBRARY}, {@code MANAGE_PROVIDER_CONNECTIONS},
     * {@code USE_WORKSPACE_RUNTIME}, {@code MANAGE_WORKSPACE_RUNTIME},
     * {@code MANAGE_WORKSPACE_POLICY}) are deliberately <b>not</b> here: forbidding them made every
     * {@code WS_EDITOR} role unbindable to an agent and would also forbid an agent from running code
     * ({@code USE_WORKSPACE_RUNTIME}).</p>
     */
    private static final Set<String> AGENT_FORBIDDEN_ATOMS = Set.of(
            // instance-domain content / secret
            ToolFaceRegistry.ACTION_READ_INSTANCE_CONTENT,
            ToolFaceRegistry.ACTION_WRITE_INSTANCE_CONTENT,
            ToolFaceRegistry.ACTION_VIEW_SECRET_CONTENT,
            // credentials
            ToolFaceRegistry.ACTION_CREDENTIAL_USE,
            ToolFaceRegistry.ACTION_CREDENTIAL_REVEAL,
            ToolFaceRegistry.ACTION_CREDENTIAL_MANAGE,
            // accounts / templates / roles / principals
            ToolFaceRegistry.ACTION_CREATE_ACCOUNT,
            ToolFaceRegistry.ACTION_CREATE_TEMPLATE,
            ToolFaceRegistry.ACTION_MANAGE_ROLES,
            // PLAN-0673 M2 (D-166): an agent principal may never hold the human grant bypass.
            ToolFaceRegistry.ACTION_GRANT_ANY_ATOM,
            // BL-345 (user ruling 2026-11-06): "write my own subject's memory" is a human-account
            // capability. An agent principal is a grantee, not an owner of user data — letting it
            // hold this atom would let tool writes target the human's own subject memory.
            ToolFaceRegistry.ACTION_MEMORY_WRITE_SELF,
            // PLAN-0750 M1 (G1): creating an agent principal is an account-level capability, same
            // family as MEMORY_WRITE_SELF — an agent principal is a grantee, never a creator, so it
            // may never hold this atom.
            ToolFaceRegistry.ACTION_CREATE_OWN_AGENT,
            ToolFaceRegistry.ACTION_MANAGE_AGENT_PRINCIPALS,
            // caps
            CAP_INSTANCE_SUPER,
            CAP_INSTANCE_ADMIN,
            CAP_WORKSPACE_ADMIN,
            // workspace management faces
            ToolFaceRegistry.ACTION_MANAGE_WORKSPACE_AGENTS,
            ToolFaceRegistry.ACTION_MANAGE_WORKSPACE_MEMBERS,
            // PLAN-0691 T1.3 (M1): an agent principal is a grantee, not a plugin administrator —
            // it may not install (PLUGIN_MANAGE), bind (PLUGIN_BIND) or touch the plugin data plane
            // (PLUGIN_DATA). PLUGIN_INVOKE is deliberately NOT here: invoking a bound builtin
            // plugin is the one plugin verb an agent may hold by default.
            ToolFaceRegistry.ACTION_PLUGIN_MANAGE,
            ToolFaceRegistry.ACTION_PLUGIN_BIND,
            ToolFaceRegistry.ACTION_PLUGIN_DATA,
            // D-928 / PLAN-0766: deployment-wide default management is an instance-domain act,
            // same family as WRITE_INSTANCE_CONTENT.
            ToolFaceRegistry.ACTION_MANAGE_WORKSPACE_DEFAULT_CONFIG,
            // V156 / D-1019: a personal library belongs to one human account; an agent principal has
            // no personal library of its own, so this atom stays outside the agent face.
            ToolFaceRegistry.ACTION_MANAGE_PERSONAL_SKILLS,
            // task-1695: an agent may propose decisions but may never make one effective.
            ToolFaceRegistry.ACTION_DECISION_EFFECTIVE,
            // PLAN-0773 M2-2 (tasks.md:57 判据「进」): org-unit governance is human administration —
            // an agent principal is a grantee, never an org-unit administrator, so all three atoms
            // stay outside the agent face. This also keeps OrgUnitGovernancePolicy honest: an agent
            // role can never become a governance role by construction, not by a second check.
            ToolFaceRegistry.ACTION_MANAGE_ORG_UNITS,
            ToolFaceRegistry.ACTION_MANAGE_ORG_UNIT_MEMBERS,
            ToolFaceRegistry.ACTION_READ_ORG_UNIT_MEMBERS);

    private static final List<String> ACTION_ATOM_NAMES = List.of(
            ToolFaceRegistry.ACTION_READ,
            ToolFaceRegistry.ACTION_WRITE,
            ToolFaceRegistry.ACTION_DELETE,
            ToolFaceRegistry.ACTION_EXEC,
            ToolFaceRegistry.ACTION_NETWORK,
            ToolFaceRegistry.ACTION_CREDENTIAL_USE,
            ToolFaceRegistry.ACTION_CREDENTIAL_REVEAL,
            ToolFaceRegistry.ACTION_CREDENTIAL_MANAGE,
            ToolFaceRegistry.ACTION_CREATE_ACCOUNT,
            ToolFaceRegistry.ACTION_CREATE_TEMPLATE,
            ToolFaceRegistry.ACTION_MANAGE_WORKSPACE_AGENTS,
            ToolFaceRegistry.ACTION_SPAWN_AGENT,
            ToolFaceRegistry.ACTION_CREATE_SCHEDULED_TASK,
            ToolFaceRegistry.ACTION_MANAGE_SCHEDULED_TASK,
            ToolFaceRegistry.ACTION_MANAGE_ROLES,
            // PLAN-0750 M1 (G1, user ruling 2026-11-10): user-level agent-principal creation with
            // owner = actor and no Workspace binding. Independent of CREATE_ACCOUNT (instance tier,
            // proxy) and MANAGE_WORKSPACE_AGENTS (workspace tier) — never alias-merged (design #3).
            ToolFaceRegistry.ACTION_CREATE_OWN_AGENT,
            // PLAN-0629 D29-24/34: the agent tool channel writing subject memory. Stored as an atom
            // and deliberately seeded into NO default role, which is the mechanical form of
            // "tool writes are denied by default". Scope class stays `both`: memory is isolated by
            // (principal, workspace), so a workspace-scoped grant is meaningful (an instance-scoped
            // one means "in every workspace", the same shape as workspace:admin).
            ToolFaceRegistry.ACTION_MEMORY_WRITE,
            // BL-345 (user ruling 2026-11-06): user-tier atom for writing a principal the actor owns.
            // Scope class stays `both` like MEMORY_WRITE (memory is keyed by principal, the grant is
            // evaluated in a workspace). Default-granted to USER/ADMIN/WS_*; MEMORY_WRITE (any
            // subject) stays SUPER_ADMIN + WS_OWNER only.
            ToolFaceRegistry.ACTION_MEMORY_WRITE_SELF,
            // PLAN-0651 M1 (D51-26/D51-27): management atoms replacing the coarse
            // instance-administrator bypass on the agent-principal and member faces.
            ToolFaceRegistry.ACTION_MANAGE_AGENT_PRINCIPALS,
            ToolFaceRegistry.ACTION_MANAGE_WORKSPACE_MEMBERS,
            // PLAN-0651 M2 T2.1 (D51-27): the P1 face atoms. 19 + 8 = 27 action atoms; the terminal
            // count 27 = the 17 original atoms + the 10 this plan adds (N1/N10 landed in M1).
            ToolFaceRegistry.ACTION_READ_INSTANCE_CONTENT,
            ToolFaceRegistry.ACTION_WRITE_INSTANCE_CONTENT,
            ToolFaceRegistry.ACTION_VIEW_SECRET_CONTENT,
            ToolFaceRegistry.ACTION_MANAGE_SKILL_LIBRARY,
            ToolFaceRegistry.ACTION_MANAGE_PROVIDER_CONNECTIONS,
            ToolFaceRegistry.ACTION_USE_WORKSPACE_RUNTIME,
            ToolFaceRegistry.ACTION_MANAGE_WORKSPACE_RUNTIME,
            ToolFaceRegistry.ACTION_MANAGE_WORKSPACE_POLICY,
            // PLAN-0673 M2 (D-166): the grant-side subset bypass. Instance-only, SUPER_ADMIN-only
            // default, audited on every use — never a role-name special case.
            ToolFaceRegistry.ACTION_GRANT_ANY_ATOM,
            // PLAN-0691 T1.3 (M1): the plugin binding face — four atoms, one per verb. 29 + 4 = 33
            // action atoms; the matching role seeds land in Flyway V137 (a new atom without its
            // seed row leaves SUPER_ADMIN one atom short and DefaultSetMigrationParityTest red).
            ToolFaceRegistry.ACTION_PLUGIN_MANAGE,
            ToolFaceRegistry.ACTION_PLUGIN_BIND,
            ToolFaceRegistry.ACTION_PLUGIN_INVOKE,
            ToolFaceRegistry.ACTION_PLUGIN_DATA,
            // D-928 / PLAN-0766 (task-158/159): the workspace-default layer write face. 33 + 1 = 34
            // action atoms; the matching role seeds land in Flyway V153.
            ToolFaceRegistry.ACTION_MANAGE_WORKSPACE_DEFAULT_CONFIG,
            // V156 / D-1019 (task-221): the personal skill library write face. 34 + 1 = 35 action
            // atoms; the matching role seeds land in Flyway V156 (roles SUPER_ADMIN/ADMIN/USER,
            // USER because the atom is default-granted to every account — D-1019).
            ToolFaceRegistry.ACTION_MANAGE_PERSONAL_SKILLS,
            // task-229 / PLAN-0773 (H1/H2/H3): the two workspace write faces that used to answer to
            // `isAuthenticated()` alone. 35 + 2 = 37 action atoms; the matching role seeds land in
            // Flyway V157 (SUPER_ADMIN/ADMIN/WS_OWNER/WS_EDITOR — WS_VIEWER deliberately absent).
            // Both stay scope class `both`, NOT instance-only: the grant names the workspace it is
            // about, which is exactly the decision #27 test (a workspace-scoped grant is meaningful
            // here). Neither is agent-forbidden: writing one workspace's configuration is a
            // workspace act, and an agent principal bound inside that workspace may hold it.
            ToolFaceRegistry.ACTION_WRITE_WORKSPACE_CONTENT,
            ToolFaceRegistry.ACTION_MANAGE_WORKSPACE_MCP,
            // PLAN-0773 M2-2 (V162): the org-unit governance atoms. 37 + 3 = 40 action atoms; the
            // matching role seed (SUPER_ADMIN, required by DefaultSetMigrationParityTest) lands in
            // V162. Scope class is NOT decided here — see INSTANCE_ONLY_ATOMS below.
            ToolFaceRegistry.ACTION_MANAGE_ORG_UNITS,
            ToolFaceRegistry.ACTION_MANAGE_ORG_UNIT_MEMBERS,
            ToolFaceRegistry.ACTION_READ_ORG_UNIT_MEMBERS,
            // task-188 MVP⑤ S2 (V172, D-1821 默认④⑤): the team-task board atom. 40 + 1 = 41 action
            // atoms; the matching role seeds land in Flyway V172 (roles SUPER_ADMIN — mirror
            // obligation — / ADMIN / USER / AGENT_USER / WS_OWNER / WS_EDITOR; ADMIN is seeded
            // because the code catalog grants it via the USER_DEFAULT_ATOMS concat and
            // DefaultSetMigrationParityTest enforces the mirror row). Scope class is both by
            // construction (absent from INSTANCE_ONLY_ATOMS below); not agent-forbidden (a
            // teammate is an agent principal; the board is a workspace-domain action, the
            // MANAGE_SKILL_LIBRARY N5-N9 precedent).
            ToolFaceRegistry.ACTION_TEAM_TASK_MANAGE,
            // task-108 / D-1908 rev3 (V178): relaxing a session's permission tier. 41 + 1 = 42
            // action atoms; the matching role seeds land in Flyway V178 (SUPER_ADMIN mirror /
            // ADMIN / WS_OWNER / WS_EDITOR). Scope class stays `both` by construction (absent from
            // INSTANCE_ONLY_ATOMS): the grant names the workspace whose sessions it covers. Not
            // agent-forbidden — an agent principal holding a workspace editor role may configure
            // sessions in that workspace, and D-1908 never grants an agent a human's session.
            ToolFaceRegistry.ACTION_SESSION_PERMISSION_CONFIGURE,
            // task-835 (approval contract §2.3): approval authority is an atom. Its canonical
            // resource is the request-scoped sentinel, not `*` — see ResourceNamespaces. 42 + 1 = 43.
            ToolFaceRegistry.ACTION_APPROVE,
            // task-935 / D-1935: may this principal derive a second instance of itself (spawn).
            // 43 + 1 = 44 action atoms. Agent presets carry it by default; human presets do not.
            ToolFaceRegistry.ACTION_CLONE,
            // task-1541 (V207): who may change a session's frozen configuration. 44 + 1 = 45 action
            // atoms. Scope class stays `both` (absent from INSTANCE_ONLY_ATOMS): the grant names the
            // workspace whose sessions it covers. Not agent-forbidden — a workspace editor principal
            // may configure sessions in that workspace (the WRITE_WORKSPACE_CONTENT precedent).
            ToolFaceRegistry.ACTION_MANAGE_SESSION_CONFIG,
            // task-1695: the collaboration faces. 45 + 5 = 50 action atoms; scope stays `both`
            // because each grant names the workspace or the caller's own global calendar.
            ToolFaceRegistry.ACTION_ANNOUNCEMENT_PUBLISH,
            ToolFaceRegistry.ACTION_DECISION_PROPOSE,
            ToolFaceRegistry.ACTION_DECISION_EFFECTIVE,
            ToolFaceRegistry.ACTION_WORKSPACE_TASK_MANAGE,
            ToolFaceRegistry.ACTION_CALENDAR_WRITE);

    private static final List<String> CAPABILITY_ATOM_NAMES = List.of(
            CAP_INSTANCE_SUPER, CAP_INSTANCE_ADMIN, CAP_WORKSPACE_ADMIN);

    /** Decision #27: the atoms that may only be bound in the instance scope. */
    private static final Set<String> INSTANCE_ONLY_ATOMS = Set.of(
            ToolFaceRegistry.ACTION_CREDENTIAL_USE,
            ToolFaceRegistry.ACTION_CREDENTIAL_REVEAL,
            ToolFaceRegistry.ACTION_CREDENTIAL_MANAGE,
            ToolFaceRegistry.ACTION_CREATE_ACCOUNT,
            ToolFaceRegistry.ACTION_CREATE_TEMPLATE,
            ToolFaceRegistry.ACTION_MANAGE_ROLES,
            // PLAN-0673 M2 (D-166): bypassing the subset rule is instance-wide authority.
            ToolFaceRegistry.ACTION_GRANT_ANY_ATOM,
            // PLAN-0750 M1 (G1): "create my own agent" is an account capability, and a workspace
            // binding of it would be meaningless (the create produces no binding at all) — so it
            // stays instance-bindable only, like the other creation atoms.
            ToolFaceRegistry.ACTION_CREATE_OWN_AGENT,
            // PLAN-0651 M1 (D51-26): instance-level agent-principal authority acts on the instance.
            ToolFaceRegistry.ACTION_MANAGE_AGENT_PRINCIPALS,
            // PLAN-0651 M2 T2.1: reading/writing instance content and revealing secrets all act on
            // the whole instance, so they stay instance-bindable only (decision #27).
            ToolFaceRegistry.ACTION_READ_INSTANCE_CONTENT,
            ToolFaceRegistry.ACTION_WRITE_INSTANCE_CONTENT,
            ToolFaceRegistry.ACTION_VIEW_SECRET_CONTENT,
            // PLAN-0691 T1.3 (M1): plugin administration acts on the instance catalog, and the
            // plugin data plane belongs to one binding (a service principal), never to a workspace
            // member — both are instance-bindable only (decision #27). PLUGIN_BIND / PLUGIN_INVOKE
            // stay `both`: binding is a workspace act and an invocation carries a workspace id.
            ToolFaceRegistry.ACTION_PLUGIN_MANAGE,
            ToolFaceRegistry.ACTION_PLUGIN_DATA,
            // D-928 / PLAN-0766: the workspace-default layer is one deployment-wide row set, so
            // its management atom is instance-bindable only (decision #27).
            ToolFaceRegistry.ACTION_MANAGE_WORKSPACE_DEFAULT_CONFIG,
            // V156 / D-1019: a personal library is keyed by the owner user id with no workspace
            // dimension at all, so the atom is instance-bindable only (decision #27) — a
            // workspace-scoped grant would have to name an owner it cannot name.
            ToolFaceRegistry.ACTION_MANAGE_PERSONAL_SKILLS,
            CAP_INSTANCE_SUPER,
            CAP_INSTANCE_ADMIN);
    // 〔待 M2-8c 定〕 PLAN-0773 M2-2: the three org-unit governance atoms are NOT listed above, and
    // that is a **state, not a ruling**. Membership of INSTANCE_ONLY_ATOMS means "bindable in the
    // instance scope only" (decision #27), so Atom.bindableIn(scopeType) is false for every
    // non-instance scope — an instance-class governance atom would be literally unbindable inside
    // an org unit. Which class the three take depends on how org-unit grants are evaluated (a new
    // scope family vs a projection onto existing scopes), and that question belongs to M2-8c. Until
    // then they fall into `both` by absence, which keeps them bindable; moving them here is a
    // one-line change once M2-8c rules. Do not "tidy" this by guessing a class.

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
        for (String name : ACTION_ATOM_NAMES) {
            String canonical = AtomNames.action(name);
            atoms.put(canonical, new Atom(canonical, scopeClassOfName(name), false,
                    actionResource(name), AGENT_FORBIDDEN_ATOMS.contains(name)));
        }
        for (String name : CAPABILITY_ATOM_NAMES) {
            String canonical = AtomNames.capability(name);
            atoms.put(canonical, new Atom(canonical, scopeClassOfName(canonical), true, WILDCARD,
                    AGENT_FORBIDDEN_ATOMS.contains(canonical)));
        }
        return Map.copyOf(atoms);
    }

    private static String scopeClassOfName(String name) {
        return INSTANCE_ONLY_ATOMS.contains(name) ? SCOPE_CLASS_INSTANCE : SCOPE_CLASS_BOTH;
    }

    /** task-830: canonical resources are derived by {@link ResourceNamespaces}, not here. */
    private static String actionResource(String actionClass) {
        return ResourceNamespaces.canonicalResourceFor(actionClass);
    }

    /**
     * The action atoms, in canonical order (50). The count in this sentence is prose, not the gate:
     * {@link PolicyVocabularyCountProseTest} derives it from this collection at test time, while
     * {@code P0ManagementAtomSeedMigrationTest} and {@code SkillReadFaceTest} pin the vocabulary itself.
     */
    public static List<String> actionAtoms() {
        return ACTION_ATOM_NAMES.stream().map(AtomNames::action).toList();
    }

    /** The 3 capability atoms, in canonical order. */
    public static List<String> capabilityAtoms() {
        return CAPABILITY_ATOM_NAMES;
    }

    public static Set<String> allAtomNames() {
        return ATOMS.keySet();
    }

    /** The instance-only atom set of decision #27 (the write-time scope guard). */
    public static Set<String> instanceOnlyAtoms() {
        return INSTANCE_ONLY_ATOMS.stream().map(name -> {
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
     * "is this subject an administrator"), every instance-only atom (the instance management set),
     * plus the workspace-administration atoms — an agent may be managed by a workspace owner, it
     * must not manage the workspace or other subjects.</p>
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
