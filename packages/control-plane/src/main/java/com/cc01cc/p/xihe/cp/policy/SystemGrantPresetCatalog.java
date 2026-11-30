package com.cc01cc.p.xihe.cp.policy;

import com.cc01cc.p.xihe.cp.entity.GrantPreset;
import com.cc01cc.p.xihe.cp.entity.GrantPresetAtom;
import com.cc01cc.p.xihe.cp.repository.GrantPresetAtomRepository;
import com.cc01cc.p.xihe.cp.repository.GrantPresetRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * PLAN-0610 T1.2: the built-in access-role catalog.
 *
 * <p>V87 seeds these rows for PostgreSQL; this class is the same catalog expressed in code so a
 * schema built from the entities (the H2 test profile, where Flyway is disabled) is seeded too,
 * and so `scope_class` stays in {@link PermissionAtomCatalog} (round-2 P1). The two sides must
 * agree: {@code DynamicGrantPresetMigrationTest} asserts the migrated rows equal
 * {@link #presetSeeds()}, which turns any drift into a failing test instead of a silent split.</p>
 *
 * <p>Ids are fixed constants shared with V87 so the bootstrap is idempotent and cross-checkable.</p>
 */
@Component
public class SystemGrantPresetCatalog {

    private static final Logger logger = LoggerFactory.getLogger(SystemGrantPresetCatalog.class);

    public static final UUID SUPER_ADMIN_ID = UUID.fromString("00000000-0000-4000-8000-000000000001");
    public static final UUID ADMIN_ID = UUID.fromString("00000000-0000-4000-8000-000000000002");
    public static final UUID USER_ID = UUID.fromString("00000000-0000-4000-8000-000000000003");
    public static final UUID WS_OWNER_ID = UUID.fromString("00000000-0000-4000-8000-000000000004");
    public static final UUID WS_EDITOR_ID = UUID.fromString("00000000-0000-4000-8000-000000000005");
    public static final UUID WS_VIEWER_ID = UUID.fromString("00000000-0000-4000-8000-000000000006");
    /** 2026-11-04 ruling (task-25): the non-administrative delegation role for agent principals. */
    public static final UUID AGENT_DELEGATOR_ID = UUID.fromString("00000000-0000-4000-8000-000000000007");
    /**
     * D-174 (user ruling): the default instance role bound to a freshly created agent principal.
     * Originally "human USER minus {@code CREATE_OWN_AGENT}"; BL-312 (user ruling 2026-11-09)
     * removed that atom from the vocabulary entirely, so AGENT_USER is now simply the base set.
     * Human USER stays untouched apart from the same atom removal; migration V127 rebinds the
     * legacy agent seed bindings (stack-1: 40 rows).
     */
    public static final UUID AGENT_USER_ID = UUID.fromString("00000000-0000-4000-8000-000000000008");

    /**
     * DSD-1500 (Q-93) R3 "A": three preset roles so an agent can work without executing. They are
     * ordinary built-in roles with fixed ids (same id space as V87/V127), NOT a new binding tier:
     * the scope of a role lives on the binding (see {@code GrantPreset}), so the same role may be
     * bound at instance scope (reach) and at workspace scope (cap reach) — exec needs both, because
     * {@code GrantIntersectionEvaluator.allows} intersects every level of the principal path.
     */
    public static final UUID AGENT_READER_ID = UUID.fromString("00000000-0000-4000-8000-000000000009");
    public static final UUID AGENT_WORKER_ID = UUID.fromString("00000000-0000-4000-8000-000000000010");
    public static final UUID WS_RUNNER_ID = UUID.fromString("00000000-0000-4000-8000-000000000011");
    /**
     * M2-3 (task-835): the org-unit governance preset. It is an ordinary built-in preset bound
     * <b>inside an org unit</b>; its atom set is exactly the D-1118 whitelist
     * ({@link OrgUnitGovernancePolicy#governanceAtoms()}), so {@code isGovernanceRole} accepts it.
     */
    public static final UUID ORG_LEADER_ID = UUID.fromString("00000000-0000-4000-8000-000000000012");

    public static final String SUPER_ADMIN = "SUPER_ADMIN";
    public static final String ADMIN = "ADMIN";
    public static final String USER = "USER";
    public static final String WS_OWNER = "WS_OWNER";
    public static final String WS_EDITOR = "WS_EDITOR";
    public static final String WS_VIEWER = "WS_VIEWER";
    public static final String AGENT_DELEGATOR = "AGENT_DELEGATOR";
    /** D-174: agent default instance role (the base set; BL-312 removed CREATE_OWN_AGENT). */
    public static final String AGENT_USER = "AGENT_USER";

    /**
     * DSD-1500 (Q-93) R3: read-only agent preset — the agent counterpart of WS_VIEWER. Read plus the
     * workspace runtime channel, nothing that writes.
     */
    public static final String AGENT_READER = "AGENT_READER";
    /**
     * DSD-1500 (Q-93) R3: read/write agent preset without exec — the "works without executing"
     * middle ground the session-permission ladder needs (read-only and full are not enough).
     */
    public static final String AGENT_WORKER = "AGENT_WORKER";
    /**
     * DSD-1500 (Q-93) R2/R3: the workload preset that carries exec. After R2 exec left the agent
     * defaults, so execution is now an explicit, per-principal act: bind WS_RUNNER at instance scope
     * (reach) and let the workspace side grant exec as well (cap or workspace-scope binding).
     */
    public static final String WS_RUNNER = "WS_RUNNER";
    /** M2-3 (V162 comment): the org-unit governance preset. */
    public static final String ORG_LEADER = "ORG_LEADER";

    /** The three instance-level system roles, used to keep one tier binding per user. */
    public static final List<String> INSTANCE_TIER_PRESETS = List.of(SUPER_ADMIN, ADMIN, USER);

    /**
     * task-859: the workspace preset a newly created agent principal is bound to when the caller
     * supplies no explicit preset set. It lives here, next to the seeds, because "what a fresh agent
     * gets by default" is a default-grant fact — {@code AgentPrincipalService} reading a local
     * literal would be a second source of truth that drifts the day the seed changes.
     */
    public static final String DEFAULT_AGENT_WORKSPACE_PRESET = WS_EDITOR;

    public record AtomRef(String actionClass, String resourcePattern) {

        static AtomRef wildcard(String actionClass) {
            String canonical = PermissionAtomCatalog.isCapabilityAtom(actionClass)
                    ? AtomNames.capability(actionClass)
                    : AtomNames.action(actionClass);
            // task-835: the canonical resource comes from the registry (credential:* for the
            // credential family, `$request` for approve — never `*` for approve, or one approval
            // would cover every resource).
            return new AtomRef(canonical, ResourceNamespaces.canonicalResourceFor(actionClass));
        }
    }

    public record PresetSeed(UUID id, String name, String displayName, String description, List<AtomRef> atoms) {
    }

    /** The complete {@code mcp:*} ceiling (all gateway actions), for SUPER_ADMIN and ADMIN. */
    public static List<AtomRef> mcpCeilingAtoms() {
        return mcpCeiling(MCP_GATEWAY_ACTIONS);
    }

    private static List<AtomRef> mcpCeiling(List<String> actions) {
        return actions.stream()
                .map(action -> new AtomRef(AtomNames.action(action), ResourceNamespaces.MCP_WILDCARD))
                .toList();
    }

    private static final List<AtomRef> CREDENTIAL_ATOMS = List.of(
            AtomRef.wildcard(ToolFaceRegistry.ACTION_CREDENTIAL_USE),
            AtomRef.wildcard(ToolFaceRegistry.ACTION_CREDENTIAL_REVEAL),
            AtomRef.wildcard(ToolFaceRegistry.ACTION_CREDENTIAL_MANAGE));

    /**
     * task-1541 (V207) / task-108 (V178): the two <b>session-scoped write faces</b> one family.
     * Both act on sessions inside the granted scope, and both keep the session's own creator as a
     * separate condition (tier relaxation pins {@code sessions.user_id}; a configuration write
     * accepts the owner without an atom at all, per task-1528 {@code role=OWNER}).
     *
     * <p>They are seeded as a list rather than per role because three roles carry exactly this pair
     * (ADMIN / WS_OWNER / WS_EDITOR): three copies of the same pair is how a future atom lands in
     * one role and not the others. WS_VIEWER stays out of the family by not listing it.</p>
     */
    private static final List<AtomRef> SESSION_WRITE_ATOMS = List.of(
            AtomRef.wildcard(ToolFaceRegistry.ACTION_SESSION_PERMISSION_CONFIGURE),
            AtomRef.wildcard(ToolFaceRegistry.ACTION_MANAGE_SESSION_CONFIG));

    /**
     * task-870 / D-1921: the action atoms whose calls can travel through the external MCP gateway.
     * The {@code mcp:*} ceiling is seeded on the same actions, so a gateway call is
     * {@code (action × objectResource) AND (action × mcp:<serverId>)}. Only the human
     * administration presets receive the wildcard; agent presets get a server id explicitly.
     */
    private static final List<String> MCP_GATEWAY_ACTIONS = List.of(
            ToolFaceRegistry.ACTION_READ,
            ToolFaceRegistry.ACTION_WRITE,
            ToolFaceRegistry.ACTION_DELETE,
            ToolFaceRegistry.ACTION_EXEC,
            ToolFaceRegistry.ACTION_NETWORK,
            ToolFaceRegistry.ACTION_PLUGIN_INVOKE);

    /** WS_OWNER does not hold {@code network}, so its MCP ceiling mirrors its own action set. */
    private static final List<AtomRef> WS_OWNER_MCP_CEILING = mcpCeiling(List.of(
            ToolFaceRegistry.ACTION_READ,
            ToolFaceRegistry.ACTION_WRITE,
            ToolFaceRegistry.ACTION_DELETE,
            ToolFaceRegistry.ACTION_EXEC,
            ToolFaceRegistry.ACTION_PLUGIN_INVOKE));

    private static final List<AtomRef> BASE_ATOMS = List.of(
            AtomRef.wildcard(ToolFaceRegistry.ACTION_READ),
            AtomRef.wildcard(ToolFaceRegistry.ACTION_WRITE),
            AtomRef.wildcard(ToolFaceRegistry.ACTION_DELETE),
            AtomRef.wildcard(ToolFaceRegistry.ACTION_EXEC),
            AtomRef.wildcard(ToolFaceRegistry.ACTION_NETWORK),
            // PLAN-0691 T1.3 (M1) spec B-4: invoking an already-bound BUILTIN plugin is part of the
            // base set every non-viewer account/agent carries. It is deliberately in BASE_ATOMS and
            // not per role, because "builtin ⇒ default set" must be one expression; a third-party
            // plugin gets no default at all (explicit grant only), which is expressed by the atom
            // being the only plugin atom an agent may hold (AGENT_FORBIDDEN_ATOMS excludes it).
            // WS_VIEWER stays out on purpose: invocation executes a tool face, and a read-only role
            // must not be able to run one.
            AtomRef.wildcard(ToolFaceRegistry.ACTION_PLUGIN_INVOKE),
            // task-1695: every member may propose a decision and manage their own calendar. Publishing
            // announcements and transitioning a decision to effective remain narrower grants.
            AtomRef.wildcard(ToolFaceRegistry.ACTION_DECISION_PROPOSE),
            AtomRef.wildcard(ToolFaceRegistry.ACTION_CALENDAR_WRITE),
            // task-188 MVP⑤ S2 (V172, D-1821 默认④⑤): the shared team-task board atom is part of
            // the base set every non-viewer account/agent carries — a teammate (agent principal)
            // must be able to claim/complete board tasks, and the session human owner must be able
            // to command the board, without an explicit grant. In BASE_ATOMS (not per-role) because
            // "base set" must be one expression: AGENT_USER holds it directly, USER inherits via
            // USER_DEFAULT_ATOMS concat below (and ADMIN via its concat of USER_DEFAULT_ATOMS —
            // the established inheritance, see the USER_DEFAULT_ATOMS doc). WS_OWNER/WS_EDITOR
            // carry it in their own seeds below; WS_VIEWER stays out (read-only role, no board
            // writes). Never agent-forbidden: the board is a workspace-domain action.
            AtomRef.wildcard(ToolFaceRegistry.ACTION_TEAM_TASK_MANAGE));

    /**
     * DSD-1500 (Q-93) R2 "A": the agent default set is {@link #BASE_ATOMS} <b>minus exec</b>.
     *
     * <p>Why a separate list instead of deleting EXEC from {@code BASE_ATOMS}: BASE_ATOMS is the
     * human registration base — {@link #USER} inherits it verbatim (and ADMIN/SUPER_ADMIN through
     * USER). Human users keep exec; only the <i>agent</i> default loses it. Removing it from
     * BASE_ATOMS would strip exec from every human account, which is a different (bigger) ruling
     * nobody made.</p>
     *
     * <p>Why exec leaves the agent default at all: a fresh agent principal is bound to AGENT_USER
     * (instance) + WS_EDITOR (workspace), and the runtime's default backend is the Windows host with
     * "no sandbox, no policy" (packages/runtime/src/job_host_adapter.rs:1-5) — so "exec in the
     * default set" equals "unbounded command execution on the host, by default". Execution is now
     * an explicit act: bind {@link #WS_RUNNER} (per-principal, both levels — see the role seed).</p>
     */
    private static final List<AtomRef> AGENT_BASE_ATOMS = List.of(
            AtomRef.wildcard(ToolFaceRegistry.ACTION_READ),
            AtomRef.wildcard(ToolFaceRegistry.ACTION_WRITE),
            AtomRef.wildcard(ToolFaceRegistry.ACTION_DELETE),
            AtomRef.wildcard(ToolFaceRegistry.ACTION_NETWORK),
            AtomRef.wildcard(ToolFaceRegistry.ACTION_PLUGIN_INVOKE),
            AtomRef.wildcard(ToolFaceRegistry.ACTION_TEAM_TASK_MANAGE),
            AtomRef.wildcard(ToolFaceRegistry.ACTION_DECISION_PROPOSE),
            AtomRef.wildcard(ToolFaceRegistry.ACTION_CALENDAR_WRITE),
            // task-935 / D-1935: an agent may derive a second instance of itself by default;
            // human presets deliberately do not carry this atom.
            AtomRef.wildcard(ToolFaceRegistry.ACTION_CLONE));

    /**
     * The registration default set. PLAN-0750 M1 (G1 = (1a), user ruling 2026-11-10) restores the
     * own-agent creation atom — with the new user-level semantics: owner = the actor and no
     * Workspace binding is produced. It is deliberately ONE atom, independent of
     * MANAGE_WORKSPACE_AGENTS (workspace tier) and CREATE_ACCOUNT (instance tier): creating for
     * someone else still needs those, and the three are never alias-merged (design #3/#7).
     *
     * <p>ADMIN and SUPER_ADMIN derive from this list (ADMIN {@code concat(USER_DEFAULT_ATOMS, …)},
     * SUPER_ADMIN from {@link #superAdminAtoms()}), so they inherit the atom without a second
     * literal — one expression, no "role missing an atom" hole. AGENT_USER is the bare
     * {@link #BASE_ATOMS} and therefore never carries it (agent-principal-forbidden).</p>
     */
    private static final List<AtomRef> USER_DEFAULT_ATOMS = concat(BASE_ATOMS,
            List.of(
                    // PLAN-0750 M1: an ordinary account may create its own user-level principal.
                    AtomRef.wildcard(ToolFaceRegistry.ACTION_CREATE_OWN_AGENT),
                    // BL-345 (user ruling 2026-11-06): every registered account may write the
                    // memory of a principal it owns. MEMORY_WRITE (any subject) is NOT here.
                    AtomRef.wildcard(ToolFaceRegistry.ACTION_MEMORY_WRITE_SELF),
                    // V156 / D-1019 (task-221): every account owns a personal skill library, so the
                    // write atom is part of the registration default set — the face's shape, not a
                    // privilege. A user row of this atom never leaves the user's own library.
                    AtomRef.wildcard(ToolFaceRegistry.ACTION_MANAGE_PERSONAL_SKILLS)));

    private final GrantPresetRepository roleRepository;
    private final GrantPresetAtomRepository permissionRepository;

    public SystemGrantPresetCatalog(GrantPresetRepository roleRepository,
                                   GrantPresetAtomRepository permissionRepository) {
        this.roleRepository = roleRepository;
        this.permissionRepository = permissionRepository;
    }

    /** The built-in catalog: 3 instance roles (SUPER_ADMIN/ADMIN/USER) + 3 workspace roles. */
    public static List<PresetSeed> presetSeeds() {
        return List.of(
                new PresetSeed(SUPER_ADMIN_ID, SUPER_ADMIN, "Super Administrator",
                        "Instance scope: every action atom plus every capability atom. Immutable.",
                        superAdminAtoms()),
                new PresetSeed(ADMIN_ID, ADMIN, "Administrator",
                        "Instance scope: the user default set plus the three credential atoms, "
                                + "instance:admin, workspace:admin, the PLAN-0651 management "
                                + "atoms (agent principals, workspace members) and MANAGE_ROLES "
                                + "(PLAN-0673 D-168: ADMIN may delegate role management, bounded by "
                                + "the subset rule).",
                        concat(USER_DEFAULT_ATOMS, CREDENTIAL_ATOMS,
                                List.of(AtomRef.wildcard(PermissionAtomCatalog.CAP_INSTANCE_ADMIN),
                                        AtomRef.wildcard(PermissionAtomCatalog.CAP_WORKSPACE_ADMIN),
                                        // PLAN-0673 M3 (D-168, migration V125): ADMIN administers
                                        // roles/bindings, but only within its own atom set (the
                                        // subset guard answers 403 PRIVILEGE_ESCALATION otherwise).
                                        AtomRef.wildcard(ToolFaceRegistry.ACTION_MANAGE_ROLES),
                                        // PLAN-0691 T1.3 (M1) spec B-4: the instance-administrator
                                        // fixed set gains plugin administration and binding. Both are
                                        // agent-forbidden and ADMIN is not an agent-bindable role, so
                                        // BL-349's constraint is untouched. PLUGIN_DATA stays out: no
                                        // human default at all (the data plane belongs to a binding).
                                        AtomRef.wildcard(ToolFaceRegistry.ACTION_PLUGIN_MANAGE),
                                        AtomRef.wildcard(ToolFaceRegistry.ACTION_PLUGIN_BIND),
                                        // D-928 / PLAN-0766 (task-158 contract): the workspace-default
                                        // layer write atom sits in the fixed instance-administrator
                                        // set; the matching seed rows land in Flyway V153.
                                        AtomRef.wildcard(
                                                ToolFaceRegistry.ACTION_MANAGE_WORKSPACE_DEFAULT_CONFIG),
                                        AtomRef.wildcard(
                                                ToolFaceRegistry.ACTION_MANAGE_AGENT_PRINCIPALS),
                                        AtomRef.wildcard(
                                                ToolFaceRegistry.ACTION_MANAGE_WORKSPACE_MEMBERS),
                                        // PLAN-0651 M2 T2.1: every P1 atom is in the fixed
                                        // instance-administrator set (D51-27 default grant set).
                                        AtomRef.wildcard(
                                                ToolFaceRegistry.ACTION_READ_INSTANCE_CONTENT),
                                        AtomRef.wildcard(
                                                ToolFaceRegistry.ACTION_WRITE_INSTANCE_CONTENT),
                                        AtomRef.wildcard(
                                                ToolFaceRegistry.ACTION_VIEW_SECRET_CONTENT),
                                        AtomRef.wildcard(
                                                ToolFaceRegistry.ACTION_MANAGE_SKILL_LIBRARY),
                                        AtomRef.wildcard(
                                                ToolFaceRegistry.ACTION_MANAGE_PROVIDER_CONNECTIONS),
                                        AtomRef.wildcard(
                                                ToolFaceRegistry.ACTION_USE_WORKSPACE_RUNTIME),
                                        AtomRef.wildcard(
                                                ToolFaceRegistry.ACTION_MANAGE_WORKSPACE_RUNTIME),
                                        AtomRef.wildcard(
                                                ToolFaceRegistry.ACTION_MANAGE_WORKSPACE_POLICY),
                                        // task-229 / PLAN-0773: the fixed instance-administrator set
                                        // already carries the workspace-layer management atoms
                                        // (MANAGE_WORKSPACE_POLICY / RUNTIME / PROVIDER_CONNECTIONS
                                        // above), so ADMIN must hold the two new workspace write
                                        // faces as well. Not doing it would not "protect" anyone —
                                        // it would silently REMOVE the instance administrator's
                                        // ability to write a workspace's configuration and MCP
                                        // servers, a capability the same set grants for the sibling
                                        // domains. Adding them keeps the family consistent; the
                                        // non-member 404 and the VIEWER 403 are enforced by the
                                        // endpoints, not by this set.
                                        AtomRef.wildcard(
                                                ToolFaceRegistry.ACTION_WRITE_WORKSPACE_CONTENT),
                                        AtomRef.wildcard(
                                                ToolFaceRegistry.ACTION_MANAGE_WORKSPACE_MCP),
                                        // task-835 (approval contract §2.3): ADMIN may decide pending
                                        // approvals; the criterion is (action:approve, the request's
                                        // resource), never "is the run owner". The seed row carries the
                                        // request-scoped sentinel, not `*`.
                                        AtomRef.wildcard(ToolFaceRegistry.ACTION_APPROVE)),
                                List.of(AtomRef.wildcard(
                                                ToolFaceRegistry.ACTION_ANNOUNCEMENT_PUBLISH),
                                        AtomRef.wildcard(
                                                ToolFaceRegistry.ACTION_WORKSPACE_TASK_MANAGE),
                                        AtomRef.wildcard(
                                                ToolFaceRegistry.ACTION_DECISION_EFFECTIVE)),
                                // task-108 (V178) + task-1541 (V207): the session write faces, seeded
                                // as one family (see SESSION_WRITE_ATOMS); ADMIN keeps parity with the
                                // fixed instance-administrator set.
                                SESSION_WRITE_ATOMS,
                                mcpCeilingAtoms())),
                new PresetSeed(USER_ID, USER, "User",
                        "Instance scope: the registration minimal set "
                                + "(read/write/delete/exec/network + PLUGIN_INVOKE) plus the "
                                + "own-agent create atom (PLAN-0750 M1) and the own-principal "
                                + "memory atom.",
                        USER_DEFAULT_ATOMS),
                new PresetSeed(WS_OWNER_ID, WS_OWNER, "Workspace Owner",
                        "Workspace scope: editor actions plus workspace agent management "
                                + "and workspace:admin.",
                        concat(List.of(
                                        AtomRef.wildcard(ToolFaceRegistry.ACTION_READ),
                                        AtomRef.wildcard(ToolFaceRegistry.ACTION_WRITE),
                                        AtomRef.wildcard(ToolFaceRegistry.ACTION_DELETE),
                                        AtomRef.wildcard(ToolFaceRegistry.ACTION_EXEC)),
                                List.of(AtomRef.wildcard(ToolFaceRegistry.ACTION_MANAGE_WORKSPACE_AGENTS),
                                        AtomRef.wildcard(PermissionAtomCatalog.CAP_WORKSPACE_ADMIN),
                                        // BL-345 (user ruling 2026-11-06, B): workspace administrators
                                        // write ANY subject's memory; MEMORY_WRITE implies the self face.
                                        // BL-349 (P0): WS_* roles are bindable to agent principals, so they
                                        // must NOT carry the agent-forbidden self atom — the human USER /
                                        // ADMIN roles provide "write my own" instead.
                                        AtomRef.wildcard(ToolFaceRegistry.ACTION_MEMORY_WRITE),
                                        // PLAN-0691 T1.3 (M1): the owner may invoke bound builtin
                                        // plugins. PLUGIN_BIND is NOT here on purpose — it is
                                        // agent-forbidden and this role is agent-bindable (BL-349),
                                        // so binding stays an instance-administrator act in M1.
                                        AtomRef.wildcard(
                                                ToolFaceRegistry.ACTION_PLUGIN_INVOKE),
                                        // PLAN-0651 M2 T2.1: owner manages skills, providers, runtime
                                        // and workspace policy; N10 (members) stays unassigned by
                                        // ruling D51-26.
                                        AtomRef.wildcard(
                                                ToolFaceRegistry.ACTION_MANAGE_SKILL_LIBRARY),
                                        AtomRef.wildcard(
                                                ToolFaceRegistry.ACTION_MANAGE_PROVIDER_CONNECTIONS),
                                        AtomRef.wildcard(
                                                ToolFaceRegistry.ACTION_USE_WORKSPACE_RUNTIME),
                                        AtomRef.wildcard(
                                                ToolFaceRegistry.ACTION_MANAGE_WORKSPACE_RUNTIME),
                                        AtomRef.wildcard(
                                                ToolFaceRegistry.ACTION_MANAGE_WORKSPACE_POLICY),
                                        // task-229 / PLAN-0773: the owner may rewrite this
                                        // workspace's configuration and MCP servers. Workspace
                                        // scope, so the grant names the workspace it is about —
                                        // the same shape as the atoms above.
                                        AtomRef.wildcard(
                                                ToolFaceRegistry.ACTION_WRITE_WORKSPACE_CONTENT),
                                        AtomRef.wildcard(
                                                ToolFaceRegistry.ACTION_MANAGE_WORKSPACE_MCP),
                                        // task-188 MVP⑤ S2 (V172): the workspace owner commands the
                                        // shared team-task board (workspace-domain action; the tree
                                        // sits inside this workspace).
                                        AtomRef.wildcard(
                                                ToolFaceRegistry.ACTION_TEAM_TASK_MANAGE),
                                        AtomRef.wildcard(
                                                ToolFaceRegistry.ACTION_ANNOUNCEMENT_PUBLISH),
                                        AtomRef.wildcard(
                                                ToolFaceRegistry.ACTION_WORKSPACE_TASK_MANAGE),
                                        AtomRef.wildcard(
                                                ToolFaceRegistry.ACTION_DECISION_PROPOSE),
                                        AtomRef.wildcard(
                                                ToolFaceRegistry.ACTION_CALENDAR_WRITE),
                                        AtomRef.wildcard(
                                                ToolFaceRegistry.ACTION_DECISION_EFFECTIVE),
                                        // task-835 (approval contract §2.3): a workspace owner decides
                                        // approvals for this workspace. Same request-scoped resource rule
                                        // as ADMIN; grant scope already limits the candidate set.
                                        AtomRef.wildcard(ToolFaceRegistry.ACTION_APPROVE)),
                                // task-108 (V178) + task-1541 (V207): the owner administers the
                                // sessions of this workspace; a tier relaxation still pins the actor to
                                // the session's creator, and a config write accepts the creator without
                                // an atom at all (task-1528 `role=OWNER`).
                                SESSION_WRITE_ATOMS,
                                WS_OWNER_MCP_CEILING)),
                new PresetSeed(WS_EDITOR_ID, WS_EDITOR, "Workspace Editor",
                        // DSD-1500 (Q-93) R2: exec left the editor default as well — the intersection
                        // requires every level to hold an atom, so leaving exec here would keep the
                        // whole default stack executable (see AGENT_BASE_ATOMS).
                        "Workspace scope: read/write/delete.",
                        concat(List.of(
                                AtomRef.wildcard(ToolFaceRegistry.ACTION_READ),
                                AtomRef.wildcard(ToolFaceRegistry.ACTION_WRITE),
                                AtomRef.wildcard(ToolFaceRegistry.ACTION_DELETE),
                                // PLAN-0651 M2 T2.1: editors manage providers, runtime use and
                                // workspace policy; skills stay owner-level and N10 stays unassigned.
                                AtomRef.wildcard(
                                        ToolFaceRegistry.ACTION_MANAGE_PROVIDER_CONNECTIONS),
                                AtomRef.wildcard(ToolFaceRegistry.ACTION_USE_WORKSPACE_RUNTIME),
                                // BL-349: no MEMORY_WRITE_SELF here — WS_* is agent-bindable and the
                                // atom is agent-forbidden; the human USER role carries the self face.
                                // PLAN-0691 T1.3 (M1): PLUGIN_INVOKE is not agent-forbidden, so an
                                // editor may invoke bound builtin plugins; PLUGIN_BIND stays out for
                                // the same BL-349 reason (see WS_OWNER).
                                AtomRef.wildcard(ToolFaceRegistry.ACTION_PLUGIN_INVOKE),
                                AtomRef.wildcard(
                                        ToolFaceRegistry.ACTION_MANAGE_WORKSPACE_POLICY),
                                // task-229 / PLAN-0773: an editor writes configuration, which is
                                // the "write" half of the role's own name; WS_VIEWER stays without
                                // both atoms ("read-only member cannot change the configuration").
                                AtomRef.wildcard(
                                        ToolFaceRegistry.ACTION_WRITE_WORKSPACE_CONTENT),
                                AtomRef.wildcard(
                                        ToolFaceRegistry.ACTION_MANAGE_WORKSPACE_MCP),
                                // task-188 MVP⑤ S2 (V172): an editor may claim/drive board tasks in
                                // this workspace, same workspace-domain reasoning as the owner.
                                AtomRef.wildcard(
                                        ToolFaceRegistry.ACTION_TEAM_TASK_MANAGE),
                                AtomRef.wildcard(
                                        ToolFaceRegistry.ACTION_ANNOUNCEMENT_PUBLISH),
                                AtomRef.wildcard(
                                        ToolFaceRegistry.ACTION_WORKSPACE_TASK_MANAGE),
                                AtomRef.wildcard(
                                        ToolFaceRegistry.ACTION_DECISION_PROPOSE),
                                AtomRef.wildcard(
                                        ToolFaceRegistry.ACTION_CALENDAR_WRITE)),
                        // task-108 (V178) + task-1541 (V207): the session write faces as one family
                        // (see SESSION_WRITE_ATOMS); WS_VIEWER stays out of both.
                        SESSION_WRITE_ATOMS)),
                new PresetSeed(WS_VIEWER_ID, WS_VIEWER, "Workspace Viewer",
                        "Workspace scope: read only.",
                        List.of(AtomRef.wildcard(ToolFaceRegistry.ACTION_READ),
                                // BL-349: WS_VIEWER is agent-bindable too; the self atom lives on the
                                // human USER role, never on a workspace role.
                                // PLAN-0651 M2 T2.1: a viewer may use the workspace runtime (read the
                                // environment snapshot) but never manage it.
                                AtomRef.wildcard(
                                        ToolFaceRegistry.ACTION_USE_WORKSPACE_RUNTIME))),
                // 2026-11-04 ruling (task-25): SPAWN_AGENT is a workspace-scoped action atom, so a
                // non-administrative role can carry it and an agent principal may be bound to it.
                // Single atom on purpose: delegation grants nothing else (no MANAGE_* atoms, no
                // instance capability), and it is never granted by default — a workspace owner or
                // instance admin hands it out explicitly.
                new PresetSeed(AGENT_DELEGATOR_ID, AGENT_DELEGATOR, "Agent Delegator",
                        "Workspace scope: delegate by creating child Sessions/Runs inside the same "
                                + "workspace. Intended for agent principals; bound explicitly.",
                        List.of(AtomRef.wildcard(ToolFaceRegistry.ACTION_SPAWN_AGENT),
                                AtomRef.wildcard(ToolFaceRegistry.ACTION_CLONE))),
                // D-174 (user ruling 2026-11-05): the agent's default INSTANCE role — the base set.
                // Originally "human USER minus CREATE_OWN_AGENT" (agent-principal-forbidden);
                // BL-312 (2026-11-09) removed that atom from the vocabulary entirely, so the two
                // roles now differ only by the human MEMORY_WRITE_SELF atom.
                // Migration V127 rebinds legacy agent seed bindings (stack-1 measured 40) to it.
                // DSD-1500 (Q-93) R2: the agent default is now BASE_ATOMS minus exec. The seed keeps
                // the historical name/id (V127 rebinding stays valid) — only its atom set narrows.
                new PresetSeed(AGENT_USER_ID, AGENT_USER, "Agent User (default)",
                        "Instance scope: read/write/delete/network + PLUGIN_INVOKE — the agent "
                                + "default base set (BL-312 removed CREATE_OWN_AGENT; DSD-1500 removed "
                                + "exec).",
                        AGENT_BASE_ATOMS),
                // DSD-1500 (Q-93) R3: three presets that make "work without executing" expressible
                // without hand-assembling temp grants. All three are ordinary built-in roles: their
                // atoms are workspace-domain (no instance capability), so binding decides reach.
                new PresetSeed(AGENT_READER_ID, AGENT_READER, "Agent Reader",
                        "Instance/workspace scope: read + workspace runtime — the read-only agent "
                                + "preset (WS_VIEWER's counterpart for agent principals).",
                        List.of(AtomRef.wildcard(ToolFaceRegistry.ACTION_READ),
                                AtomRef.wildcard(ToolFaceRegistry.ACTION_USE_WORKSPACE_RUNTIME),
                                AtomRef.wildcard(ToolFaceRegistry.ACTION_CLONE))),
                new PresetSeed(AGENT_WORKER_ID, AGENT_WORKER, "Agent Worker",
                        "Instance/workspace scope: read/write/delete — the read+write agent preset "
                                + "with no exec (DSD-1500 R3).",
                        List.of(AtomRef.wildcard(ToolFaceRegistry.ACTION_READ),
                                AtomRef.wildcard(ToolFaceRegistry.ACTION_WRITE),
                                AtomRef.wildcard(ToolFaceRegistry.ACTION_DELETE),
                                AtomRef.wildcard(ToolFaceRegistry.ACTION_CLONE))),
                // Exec carrier: deliberately JUST exec + the runtime channel, so granting execution
                // never silently brings workspace administration along. Bind it at instance scope for
                // reach AND let the workspace side hold exec (cap snapshot or the same role at
                // workspace scope) — GrantIntersectionEvaluator requires every level to match.
                new PresetSeed(WS_RUNNER_ID, WS_RUNNER, "Workspace Runner",
                        "Instance/workspace scope: exec + workspace runtime — the explicit execution "
                                + "preset (DSD-1500 R2/R3). Never granted by default.",
                        List.of(AtomRef.wildcard(ToolFaceRegistry.ACTION_EXEC),
                                AtomRef.wildcard(ToolFaceRegistry.ACTION_USE_WORKSPACE_RUNTIME))),
                // M2-3 (task-835, V162 reserved this seed): org-unit governance. The atom set is the
                // D-1118 whitelist itself, not a subset chosen here — OrgUnitGovernancePolicy is the
                // owner of "what may be bound inside an org unit", and it rejects any preset holding
                // an atom outside these three. Never bound by default; an org-unit administrator is
                // the only writer.
                new PresetSeed(ORG_LEADER_ID, ORG_LEADER, "Org Leader",
                        "Org-unit scope: manage units, their members and read member lists — the "
                                + "D-1118 governance whitelist. Bound explicitly inside one org unit.",
                        List.of(AtomRef.wildcard(OrgUnitGovernancePolicy.ATOM_MANAGE_ORG_UNITS),
                                AtomRef.wildcard(OrgUnitGovernancePolicy.ATOM_MANAGE_ORG_UNIT_MEMBERS),
                                AtomRef.wildcard(OrgUnitGovernancePolicy.ATOM_READ_ORG_UNIT_MEMBERS))));
    }

    private static List<AtomRef> superAdminAtoms() {
        List<AtomRef> atoms = new java.util.ArrayList<>();
        PermissionAtomCatalog.actionAtoms().forEach(name -> atoms.add(AtomRef.wildcard(name)));
        PermissionAtomCatalog.capabilityAtoms().forEach(name -> atoms.add(AtomRef.wildcard(name)));
        // task-870: the gateway ceiling is a second resource row per action atom, not a new action.
        atoms.addAll(mcpCeilingAtoms());
        return List.copyOf(atoms);
    }

    @SafeVarargs
    private static List<AtomRef> concat(List<AtomRef>... parts) {
        List<AtomRef> merged = new java.util.ArrayList<>();
        for (List<AtomRef> part : parts) {
            merged.addAll(part);
        }
        return List.copyOf(merged);
    }

    public Optional<UUID> roleIdByName(String name) {
        return roleRepository.findByName(name).map(GrantPreset::getId);
    }

    /**
     * Idempotent bootstrap of the built-in catalog. Missing roles/atoms are inserted; existing
     * system rows are left untouched (V87 is the canonical writer on PostgreSQL).
     */
    @Transactional
    public void ensureSeeded() {
        int insertedRoles = 0;
        int insertedAtoms = 0;
        for (PresetSeed seed : presetSeeds()) {
            GrantPreset role = roleRepository.findByName(seed.name()).orElse(null);
            if (role == null) {
                role = roleRepository.save(new GrantPreset(seed.id(), seed.name(), seed.displayName(),
                        seed.description(), true));
                insertedRoles++;
            }
            UUID roleId = role.getId();
            java.util.Set<String> existing = new java.util.HashSet<>();
            permissionRepository.findByIdRoleId(roleId).forEach(row ->
                    existing.add(row.actionClass() + "|" + row.resourcePattern()));
            for (AtomRef atom : seed.atoms()) {
                if (existing.add(atom.actionClass() + "|" + atom.resourcePattern())) {
                    permissionRepository.save(new GrantPresetAtom(roleId,
                            atom.actionClass(), atom.resourcePattern()));
                    insertedAtoms++;
                }
            }
        }
        if (insertedRoles > 0 || insertedAtoms > 0) {
            logger.info("[POLICY] event=system_access_role_catalog_seeded roles={} atoms={}",
                    insertedRoles, insertedAtoms);
        }
    }
}
