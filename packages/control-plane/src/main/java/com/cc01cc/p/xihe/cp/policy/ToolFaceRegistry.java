package com.cc01cc.p.xihe.cp.policy;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Tool face registry: maps a tool name to its {@code actionClass} and {@link ToolShape}
 * (PLAN-0328 decision #30/#38, spec §8).
 *
 * <p>Action classes are <em>extensible strings</em> — the built-in set below is a starting point,
 * not a closed enum. Tools that are known but not classified resolve to
 * {@link PolicyLayer#UNCLASSIFIED_ACTION} with {@link ToolShape#OPAQUE} (default ask + no reuse).</p>
 */
public class ToolFaceRegistry {

    public record Face(String actionClass, ToolShape shape) {}

    public static final String ACTION_READ = "read";
    public static final String ACTION_WRITE = "write";
    public static final String ACTION_DELETE = "delete";
    public static final String ACTION_EXEC = "exec";
    public static final String ACTION_NETWORK = "network";
    // PLAN-0496 #1 (0494 #3/#9): the credential namespace splits into three atoms with the
    // `credential:<uuid>` / `credential:*` resource namespace; the legacy single `credential`
    // word was retired in the same dev-phase cutover (0496 #5).
    public static final String ACTION_CREDENTIAL_USE = "credential_use";
    public static final String ACTION_CREDENTIAL_REVEAL = "credential_reveal";
    public static final String ACTION_CREDENTIAL_MANAGE = "credential_manage";
    public static final String ACTION_CREATE_ACCOUNT = "CREATE_ACCOUNT";
    public static final String ACTION_CREATE_TEMPLATE = "CREATE_TEMPLATE";
    public static final String ACTION_MANAGE_WORKSPACE_AGENTS = "MANAGE_WORKSPACE_AGENTS";
    public static final String ACTION_SPAWN_AGENT = "SPAWN_AGENT";
    /**
     * task-935 / D-1935: the clone atom — may this principal derive a second instance of itself.
     * Agent presets carry it by default; human presets do not. Reusing the same child inside one
     * parent session does not consume it.
     */
    public static final String ACTION_CLONE = "clone";
    // PLAN-0489 T1.4 (0486 #9/#10): scheduled-task create and non-creator disposition
    // are independent opt-in action classes, default deny like CREATE_ACCOUNT above.
    public static final String ACTION_CREATE_SCHEDULED_TASK = "CREATE_SCHEDULED_TASK";
    public static final String ACTION_MANAGE_SCHEDULED_TASK = "MANAGE_SCHEDULED_TASK";
    // PLAN-0610 (T1.2): the fifteenth action atom — who may create/edit access roles and
    // bindings. It is a normal action atom (evaluated through grants), not a capability atom.
    public static final String ACTION_MANAGE_ROLES = "MANAGE_ROLES";
    // PLAN-0673 M2 (D-166): the bypass atom for the grant-side subset rule ("escalate"/"bind" in
    // Kubernetes terms). Instance-only; default SUPER_ADMIN only; every use must be audited.
    // Never a role-name check — the bypass is an atom like any other.
    public static final String ACTION_GRANT_ANY_ATOM = "GRANT_ANY_ATOM";
    // PLAN-0750 M1 (G1 = (1a), user ruling 2026-11-10): the atom returns with **new semantics** —
    // it authorizes creating one's own user-level agent principal (owner = the actor, and no
    // Workspace binding is produced). It never falls back to a workspace or instance tier action.
    // BL-312 (2026-11-09) deleted the original PLAN-0622 D8 shape on purpose (it bypassed the
    // workspace gate); that shape is NOT revived — the three creation actions stay independent and
    // are never alias-merged. BL-312's seed rows are re-planted by the PLAN-0750 migration, and the
    // atom is instance-only plus agent-principal-forbidden (an agent is a grantee, never an account
    // creator). Re-introduction is deliberate: PermissionAtomCatalog.atom(...) still fails closed for
    // any name that is not in the catalog, so this constant alone does not resurrect anything.
    public static final String ACTION_CREATE_OWN_AGENT = "CREATE_OWN_AGENT";

    // D-2002 Agent Owner atoms. They are field-derived from agent_principals.agent_owner_user_id,
    // never granted by role name; an agent principal may never hold any of them.
    public static final String ACTION_AGENT_OWNER_READ = "AGENT_OWNER_READ";
    public static final String ACTION_AGENT_GOVERNANCE_READ = "AGENT_GOVERNANCE_READ";
    public static final String ACTION_AGENT_OWNER_CONFIGURE = "AGENT_OWNER_CONFIGURE";
    public static final String ACTION_AGENT_CONFIGURE = "AGENT_CONFIGURE";
    public static final String ACTION_AGENT_OWNER_STOP = "AGENT_OWNER_STOP";
    public static final String ACTION_AGENT_LIFECYCLE_MANAGE = "AGENT_LIFECYCLE_MANAGE";
    public static final String ACTION_AGENT_OWNER_TRANSFER = "AGENT_OWNER_TRANSFER";
    public static final String ACTION_AGENT_OWNER_BREAK_GLASS = "AGENT_OWNER_BREAK_GLASS";
    // PLAN-0629 M1 (D29-24/34): the seventeenth action atom — writing an agent subject's memory
    // through the agent tool channel. Default-deny by construction: it is stored in the catalog
    // but seeded into NO default role (USER/ADMIN included), so an account can only use it after
    // an explicit grant. The UI/CLI channels do not consume this atom (they act as the user).
    public static final String ACTION_MEMORY_WRITE = "MEMORY_WRITE";
    // BL-345 (user ruling 2026-11-06): writing memory of a principal the actor owns. Kept separate
    // from MEMORY_WRITE on purpose: MEMORY_WRITE means "any subject" (workspace administrators), this
    // atom means "my own subject" (every registered user). An agent principal may never hold it.
    public static final String ACTION_MEMORY_WRITE_SELF = "MEMORY_WRITE_SELF";
    // PLAN-0651 M1 (D51-26/D51-27): two management atoms replacing the coarse
    // instance-administrator bypass on the agent-principal face and the member face.
    // MANAGE_AGENT_PRINCIPALS is instance-only (it acts on the instance);
    // MANAGE_WORKSPACE_MEMBERS is bindable in both scopes (a workspace role may be handed member
    // management later, WS_OWNER is deliberately not).
    // Neither may ever be granted to an agent principal (see agentPrincipalForbiddenAtoms()).
    public static final String ACTION_MANAGE_AGENT_PRINCIPALS = "MANAGE_AGENT_PRINCIPALS";
    public static final String ACTION_MANAGE_WORKSPACE_MEMBERS = "MANAGE_WORKSPACE_MEMBERS";
    // PLAN-0651 M2 T2.1 (D51-27): the remaining P1 atoms. Each answers one administrative face;
    // all of them are forbidden to agent principals, and N2/N3/N4 are instance-bindable only.
    public static final String ACTION_READ_INSTANCE_CONTENT = "READ_INSTANCE_CONTENT";
    public static final String ACTION_WRITE_INSTANCE_CONTENT = "WRITE_INSTANCE_CONTENT";
    public static final String ACTION_VIEW_SECRET_CONTENT = "VIEW_SECRET_CONTENT";
    public static final String ACTION_MANAGE_SKILL_LIBRARY = "MANAGE_SKILL_LIBRARY";
    /**
     * V156 / D-1019: writing to one's <b>own</b> personal skill library. Instance-tier atom
     * (decision #27-style: there is no workspace dimension in a personal library), default-granted
     * to every account through the USER role — it is the shape of the face, not a privilege. Reading
     * a personal library needs no atom at all (ownership is visibility); revoking this one makes
     * personal writes 403 while personal reads stay open (P-189-3). Never grantable to an agent
     * principal: an agent holds no personal library of its own.
     */
    public static final String ACTION_MANAGE_PERSONAL_SKILLS = "MANAGE_PERSONAL_SKILLS";
    public static final String ACTION_MANAGE_PROVIDER_CONNECTIONS = "MANAGE_PROVIDER_CONNECTIONS";
    public static final String ACTION_USE_WORKSPACE_RUNTIME = "USE_WORKSPACE_RUNTIME";
    public static final String ACTION_MANAGE_WORKSPACE_RUNTIME = "MANAGE_WORKSPACE_RUNTIME";
    public static final String ACTION_MANAGE_WORKSPACE_POLICY = "MANAGE_WORKSPACE_POLICY";
    /**
     * task-188 MVP⑤ S2 (D-1821 默认④⑤): the shared team-task board face — create/list/get/update
     * on team_tasks, reassign included (spawn lineage). Scope class both: the board belongs to a
     * tree inside one workspace, so a workspace-scoped grant is meaningful. Deliberately NOT
     * agent-forbidden: the teammate is an agent principal and claiming/completing a task is its
     * job (the MANAGE_SKILL_LIBRARY N5-N9 precedent: a workspace-domain action an agent may hold).
     * Default-granted through BASE_ATOMS (AGENT_USER + USER) and the WS_OWNER/WS_EDITOR seeds;
     * Flyway rows in V172. The four CP-owned tool faces (team_task_create/list/get/update) all
     * map to this one action class.
     */
    public static final String ACTION_TEAM_TASK_MANAGE = "TEAM_TASK_MANAGE";
    // task-108 / D-1908 rev3: who may RELAX a session's permission tier (widening the write
    // surface). Tightening never needs it. This is the first action atom whose name carries the
    // domain-qualified `session:permission:configure` spelling the decision uses; it is still a
    // plain action atom (validated against {@link #builtinActionClasses()}, never an authority).
    public static final String ACTION_SESSION_PERMISSION_CONFIGURE = "session:permission:configure";
    /**
     * task-1541 (DEV-017 第五步): who may change a <b>session's</b> frozen configuration snapshot.
     *
     * <p>Scope class {@code both}: the grant names the workspace whose sessions it covers, so a
     * workspace-scoped binding is meaningful (decision #27). Not agent-forbidden — it is a
     * workspace-domain act, the same family as {@code WRITE_WORKSPACE_CONTENT}.</p>
     *
     * <p><b>A session's creator needs no atom.</b> {@code role=OWNER} on the session participant row
     * (task-1528) is the owner predicate; this atom only widens the write face to workspace
     * administrators who are not that session's creator. A second "owner switch" is deliberately
     * not introduced.</p>
     */
    public static final String ACTION_MANAGE_SESSION_CONFIG = "MANAGE_SESSION_CONFIG";
    /** task-1695: may publish a workspace or instance announcement. */
    public static final String ACTION_ANNOUNCEMENT_PUBLISH = "ANNOUNCEMENT_PUBLISH";
    /** task-1695: may propose a collaboration decision (agent proposals stay proposed). */
    public static final String ACTION_DECISION_PROPOSE = "DECISION_PROPOSE";
    /** task-1695: may make a proposed decision effective or void it; human-only by default. */
    public static final String ACTION_DECISION_EFFECTIVE = "DECISION_EFFECTIVE";
    /** task-1695: may create and transition workspace-level collaboration tasks. */
    public static final String ACTION_WORKSPACE_TASK_MANAGE = "WORKSPACE_TASK_MANAGE";
    /** task-1695: may create or change calendar occurrences for the caller/workspace. */
    public static final String ACTION_CALENDAR_WRITE = "CALENDAR_WRITE";
    public static final String ACTION_SCRATCHPAD_SELF_MANAGE = "scratchpad.self_manage";
    public static final String ACTION_SCRATCHPAD_ADMIN_READ = "scratchpad.admin_read";
    /**
     * task-1840: imported-harness history is a workspace-filtered data plane. Search reads
     * metadata only; read is the explicit body-injection face. They are separate atoms so a
     * principal may browse candidates without being allowed to pull bodies into context.
     */
    public static final String ACTION_HARNESS_HISTORY_SEARCH = "harness_history.search";
    public static final String ACTION_HARNESS_HISTORY_READ = "harness_history.read";
    /**
     * task-1708: manage the caller's own automation subscriptions. Default-granted to every human
     * account and to the default agent principal; it never authorizes another owner's rows.
     */
    public static final String ACTION_AUTOMATION_SELF_MANAGE = "AUTOMATION_SELF_MANAGE";
    /**
     * task-1708: manage workspace-level automation subscriptions or another owner's rows.
     * Workspace-scoped, human-only by default, and never bindable to an agent principal.
     */
    public static final String ACTION_AUTOMATION_MANAGE = "AUTOMATION_MANAGE";
    /**
     * task-835: the approval-gate atom. The authorization criterion is
     * {@code (action:approve, the resource of THIS approval request)} — never a hard-coded
     * "is the run owner" branch. Its canonical resource is the request-scoped sentinel
     * ({@link ResourceNamespaces#REQUEST_RESOURCE}), not {@code *}: a wildcard approve grant
     * would approve every resource at once.
     */
    public static final String ACTION_APPROVE = "approve";
    /** D-928 / PLAN-0766: write access to the shared workspace-default config layer. */
    public static final String ACTION_MANAGE_WORKSPACE_DEFAULT_CONFIG = "MANAGE_WORKSPACE_DEFAULT_CONFIG";
    /**
     * task-229 / PLAN-0773 (H1): write access to <b>one workspace's</b> configuration row
     * ({@code PUT /api/v1/config/workspace/{domain}}). The symmetric counterpart of
     * {@code WRITE_INSTANCE_CONTENT} one tier down: that atom acts on the whole instance, this one
     * acts on a workspace the caller reaches. Workspace-bindable on purpose (decision #27): the
     * grant names the workspace it is about, and the endpoint's own {@code requireAccessibleWorkspace}
     * still runs first, so a non-member keeps the 404 that hides the workspace.
     *
     * <p>Default-granted to the workspace write roles only ({@code WS_OWNER}, {@code WS_EDITOR}) —
     * a read-only member of a workspace ({@code WS_VIEWER}) may not rewrite its config, which is the
     * whole point of the gate. An instance administrator ({@code ADMIN}) holds it as well, the same
     * way it already holds the other workspace-layer management atoms.</p>
     */
    public static final String ACTION_WRITE_WORKSPACE_CONTENT = "WRITE_WORKSPACE_CONTENT";
    /**
     * task-229 / PLAN-0773 (H2 + H3): write access to a workspace's MCP surface — both the legacy
     * mixed {@code mcp-config} face and the newer {@code stdio-servers} face. Deliberately
     * <b>one</b> atom for the two endpoints: they write the same underlying
     * {@code mcp_server_catalog} rows, so two atoms would let a role hold "the new door" while being
     * refused at "the legacy door" — a drift with no user-meaning. Same default set as
     * {@link #ACTION_WRITE_WORKSPACE_CONTENT}: {@code WS_OWNER} / {@code WS_EDITOR} / {@code ADMIN}.
     */
    public static final String ACTION_MANAGE_WORKSPACE_MCP = "MANAGE_WORKSPACE_MCP";
    // PLAN-0691 T1.3 (M1): the plugin binding capability face. Four atoms, one per verb, named in
    // the UPPER_SNAKE style of every other action atom (the spec's `plugin:manage` spelling is the
    // external capability wording; see spec/authz-plugin-atoms.md). Naming rule is not cosmetic:
    // DefaultSetMatrixTest / DefaultSetMigrationParityTest assert "SUPER_ADMIN holds every atom in
    // the catalog", so a catalog with two naming conventions would fork every prefix- or
    // case-based parse and audit afterwards.
    //   PLUGIN_MANAGE = instance-level plugin administration (install/enable/disable a plugin)
    //   PLUGIN_BIND   = bind a plugin to a workspace (creates the binding row)
    //   PLUGIN_INVOKE = invoke a bound plugin's tool face (the only atom an agent may hold)
    //   PLUGIN_DATA   = read/write the plugin's data plane (service/binding-scoped, never a person)
    public static final String ACTION_PLUGIN_MANAGE = "PLUGIN_MANAGE";
    public static final String ACTION_PLUGIN_BIND = "PLUGIN_BIND";
    public static final String ACTION_PLUGIN_INVOKE = "PLUGIN_INVOKE";
    public static final String ACTION_PLUGIN_DATA = "PLUGIN_DATA";
    // PLAN-0773 M2-2 (D-1118): the three org-unit governance atoms. They are the <b>whitelist</b>
    // of OrgUnitGovernancePolicy — a role may be bound inside an org unit only when its atom set is
    // a subset of these three (M2-3 seeds ORG_LEADER exactly like that).
    //
    // Scope class: **deliberately not decided here** — see the marker in PermissionAtomCatalog
    // INSTANCE_ONLY_ATOMS. Today the three fall into the default (`both`) simply by NOT being
    // listed there, which is a state, not a ruling: whether an org-unit grant is evaluated as a
    // new scope family or projected onto an existing one is M2-8c's design question, and
    // `Atom.bindableIn` makes an `instance`-class atom unusable in any non-instance scope.
    // 〔待 M2-8c 定〕
    //
    // They are NOT attached to a tool face (like the other management atoms): the vocabulary entry
    // is what GrantIntersectionEvaluator validates a grant against.
    public static final String ACTION_MANAGE_ORG_UNITS = "MANAGE_ORG_UNITS";
    public static final String ACTION_MANAGE_ORG_UNIT_MEMBERS = "MANAGE_ORG_UNIT_MEMBERS";
    public static final String ACTION_READ_ORG_UNIT_MEMBERS = "READ_ORG_UNIT_MEMBERS";

    /**
     * PLAN-0496 #2: the credential resource namespace ({@code credential:<uuid>} /
     * {@code credential:*}). task-830: the spelling lives in {@link ResourceNamespaces}.
     */
    public static final String CREDENTIAL_ACTION_PREFIX = "credential_";
    public static final String CREDENTIAL_RESOURCE_PREFIX = ResourceNamespaces.CREDENTIAL_PREFIX;
    public static final String CREDENTIAL_RESOURCE_WILDCARD = ResourceNamespaces.CREDENTIAL_WILDCARD;

    /**
     * PLAN-0628 M2b (D28-36): the skill resource namespace, spelled like the credential one —
     * {@code skill:<uuid>}. Only the spelling is new; {@code skill_read} keeps the existing {@code read}
     * atom and {@code STRUCTURED} shape, so no seeder/UI/CLI vocabulary has to move.
     * task-830: the spelling lives in {@link ResourceNamespaces}.
     */
    public static final String SKILL_RESOURCE_PREFIX = ResourceNamespaces.SKILL_PREFIX;

    private static final Set<String> READ_TOOLS = Set.of(
            "read_file", "read_file_range", "list_directory", "glob", "grep",
            "get_file_info", "watch_directory", "extract_pdf_text",
            "read_command_output", "list_background_processes", "get_background_process",
            // PLAN-0628 M2b: reading one bound skill's body is the same action as reading a file —
            // a bounded, named target. It goes into READ_TOOLS instead of getting a new atom: the
            // atom table already carries 17 entries, and adding one costs a seeder plus UI and CLI
            // word lists. Paying that for a read is not warranted (README D28-36).
            "skill_read",
            // PLAN-0686 G8: the three read-only Git tools ride the same reasoning — they read a
            // named target (status / diff / log of the workspace's own user repository), so they
            // take the existing `read` atom and STRUCTURED shape instead of a new atom or
            // `extraFaces` (spec/protocol/mcp.md §3.5).
            "git_status", "git_diff", "git_log");

    private static final Set<String> WRITE_TOOLS = Set.of(
            "write_file", "edit_file", "copy_file", "mkdir", "apply_patch");

    /**
     * DSD-1500 R1 (task-115): the face of an irreversible deletion.
     *
     * <p>These three used to sit in WRITE_TOOLS, so a delete request carried only the write atom.
     * Every write-side gate then decided on write, while HardGuard's critical-path branch (the L0
     * "never delete .git" floor) is keyed on ACTION_DELETE and never ran: the door existed,
     * nobody walked through it. The atom a delete consumes must be the atom the guard and the
     * grants speak about.
     */
    private static final Set<String> DELETE_TOOLS = Set.of(
            "delete_file", "delete_directory", "move_file");

    /**
     * Extra action domains a single tool also touches, on top of its face's primary class.
     *
     * <p>move_file is a delete AND a write: it unlinks the source (irreversible without the source
     * bytes) and creates the destination. The strictest reading wins: every touched domain must be
     * granted, so a principal holding only write still cannot move a file out of a directory it
     * may not delete from (and vice versa). That is why PolicyRequest is multi-class and the
     * verdicts combine as "any DENY wins".
     */
    private static final Map<String, List<String>> EXTRA_ACTION_CLASSES = Map.of(
            "move_file", List.of(ACTION_WRITE));

    private static final Set<String> EXEC_TOOLS = Set.of(
            "execute_command", "start_background_process", "cancel_background_process",
            // D-1985: the terminal face is real MXC PTY, not a one-shot command;
            // it still consumes the same `exec` action atom.
            "terminal_start", "terminal_write", "terminal_read", "terminal_resize",
            "terminal_close", "terminal_wait");

    private static final Set<String> NETWORK_TOOLS = Set.of("web_fetch");

    /**
     * task-993 (verdict-989 option B): the four Runtime-native browser tools.
     *
     * <p>They consume the existing {@code network} atom — browsing IS outbound network access,
     * and inventing a dedicated {@code action:browser} atom would require a new catalog entry,
     * Flyway seed rows and label plumbing before the surface could even be granted. That upgrade
     * is tracked as a follow-up; the security property here does not depend on it because
     * {@link PolicyEngine} pins every browser call to a plain ASK that no mode can bypass
     * (see {@code PolicyEngine#evaluateVerdict}).</p>
     */
    private static final Set<String> BROWSER_TOOLS = Set.of(
            "browser_navigate", "browser_snapshot", "browser_click", "browser_take_screenshot");

    /** True for the browser-control face. Used by the policy ask floor and contract tests. */
    public static boolean isBrowserTool(String toolName) {
        return toolName != null && BROWSER_TOOLS.contains(toolName);
    }

    /** The complete browser surface census (must stay at exactly four entries). */
    public static Set<String> browserTools() {
        return BROWSER_TOOLS;
    }

    /**
     * PLAN-0627 D27-20 (Q2 = C′): file names whose mutation is always approval-gated,
     * whatever the session mode is. Agents read these files as project conventions, so a
     * silent rewrite would let a run rewrite its own rules.
     *
     * <p>Path patterns are matched with {@link LayeredPolicyResolver#matches} under
     * {@link ToolShape#STRUCTURED} semantics (that is the existing path vocabulary), and the
     * comparison is case-insensitive because the workspace may live on a case-insensitive
     * filesystem.
     */
    public static final Set<String> PROTECTED_WRITE_FILENAMES = Set.of("AGENTS.md");

    private static final java.util.List<String> PROTECTED_WRITE_PATTERNS = java.util.List.of(
            "agents.md", "**/agents.md");

    /** True when any extracted resource mutates a protected file name at any depth. */
    public static boolean mutatesProtectedFile(java.util.List<String> resources) {
        if (resources == null || resources.isEmpty()) {
            return false;
        }
        for (String resource : resources) {
            if (resource == null || resource.isBlank()) {
                continue;
            }
            // task-870 consumer audit: only filesystem-shaped resources can name AGENTS.md. An
            // MCP server id (`mcp:foo/agents.md`) or another identity namespace is not a file path;
            // matching it here would ask for approval on an unrelated tool call.
            if (!ResourceNamespaces.isPathResource(resource)) {
                continue;
            }
            String normalized = resource.replace('\\', '/').toLowerCase(java.util.Locale.ROOT);
            // cp-2 (L1 预存清偿): redundant LEADING "./" segments must not let a protected-file
            // write slip past the ask tier -- PathKey.lexical rejects dot segments fail-closed and
            // the name match inherited that, so "./deep/AGENTS.md" matched nothing and auto mode
            // ALLOWed it. Strip only the leading "./" (looped); mid-path dot segments are left
            // fail-closed on purpose: this name check is defense-in-depth and must never resolve
            // paths the lexical containment layer rejected.
            while (normalized.startsWith("./")) {
                normalized = normalized.substring(2);
            }
            for (String pattern : PROTECTED_WRITE_PATTERNS) {
                if (LayeredPolicyResolver.matches(pattern, normalized, ToolShape.STRUCTURED)) {
                    return true;
                }
            }
        }
        return false;
    }

    private final Map<String, Face> faces;

    // Extra domains per tool; an explicitly classified face (extraFaces) inherits none.
    private final Map<String, List<String>> extraActionClasses;

    public ToolFaceRegistry() {
        this(Map.of());
    }

    /** Extra faces (e.g. classified third-party MCP tools) layered on top of the built-ins. */
    public ToolFaceRegistry(Map<String, Face> extraFaces) {
        var builder = new java.util.HashMap<String, Face>();
        READ_TOOLS.forEach(tool -> builder.put(tool, new Face(ACTION_READ, ToolShape.STRUCTURED)));
        WRITE_TOOLS.forEach(tool -> builder.put(tool, new Face(ACTION_WRITE, ToolShape.STRUCTURED)));
        DELETE_TOOLS.forEach(tool -> builder.put(tool, new Face(ACTION_DELETE, ToolShape.STRUCTURED)));
        NETWORK_TOOLS.forEach(tool -> builder.put(tool, new Face(ACTION_NETWORK, ToolShape.STRUCTURED)));
        BROWSER_TOOLS.forEach(tool -> builder.put(tool, new Face(ACTION_NETWORK, ToolShape.STRUCTURED)));
        EXEC_TOOLS.forEach(tool -> builder.put(tool, new Face(ACTION_EXEC, ToolShape.INTERPRETER)));
        builder.put("spawn_agent", new Face(ACTION_SPAWN_AGENT, ToolShape.STRUCTURED));
        // task-188 MVP⑤ S2: the four CP-owned team-task board tools. All map to the single
        // TEAM_TASK_MANAGE action class (D-1821 默认④: board write = one atom; the four verbs are
        // one face's operations, not four privileges). STRUCTURED like spawn_agent — CP parses
        // the arguments (subject/blockedBy/writeScopes...) before any row is touched.
        builder.put("team_task_create", new Face(ACTION_TEAM_TASK_MANAGE, ToolShape.STRUCTURED));
        builder.put("team_task_list", new Face(ACTION_TEAM_TASK_MANAGE, ToolShape.STRUCTURED));
        builder.put("team_task_get", new Face(ACTION_TEAM_TASK_MANAGE, ToolShape.STRUCTURED));
        builder.put("team_task_update", new Face(ACTION_TEAM_TASK_MANAGE, ToolShape.STRUCTURED));
        // task-2205: all notebook verbs share the self-manage atom.
        builder.put("scratchpad_create", new Face(ACTION_SCRATCHPAD_SELF_MANAGE, ToolShape.STRUCTURED));
        builder.put("scratchpad_append", new Face(ACTION_SCRATCHPAD_SELF_MANAGE, ToolShape.STRUCTURED));
        builder.put("scratchpad_import", new Face(ACTION_SCRATCHPAD_SELF_MANAGE, ToolShape.STRUCTURED));
        builder.put("scratchpad_replace_range", new Face(ACTION_SCRATCHPAD_SELF_MANAGE, ToolShape.STRUCTURED));
        builder.put("scratchpad_clear", new Face(ACTION_SCRATCHPAD_SELF_MANAGE, ToolShape.STRUCTURED));
        builder.put("scratchpad_read", new Face(ACTION_SCRATCHPAD_SELF_MANAGE, ToolShape.STRUCTURED));
        builder.put("scratchpad_overview", new Face(ACTION_SCRATCHPAD_SELF_MANAGE, ToolShape.STRUCTURED));
        // PLAN-0497 M0 冻结：CP-owned credential delivery tool — face=credential_use,
        // STRUCTURED; authorization runs the credential_use evaluation on the
        // credential:<id> resource extracted from the tool arguments.
        builder.put("acquire_credential", new Face(ACTION_CREDENTIAL_USE, ToolShape.STRUCTURED));
        // Built before the override so an explicitly classified tool keeps exactly the class it
        // declares, with no inherited extra domains from the built-in table.
        var extras = new java.util.HashMap<String, List<String>>(EXTRA_ACTION_CLASSES);
        builder.putAll(extraFaces);
        extras.keySet().removeAll(extraFaces.keySet());
        this.extraActionClasses = Map.copyOf(extras);
        this.faces = Map.copyOf(builder);
    }

    /** True when the tool is present in the registry (built-in or explicitly classified). */
    public boolean known(String tool) {
        return tool != null && faces.containsKey(tool);
    }

    public Face faceOf(String tool) {
        Face face = tool == null ? null : faces.get(tool);
        return face != null ? face : new Face(PolicyLayer.UNCLASSIFIED_ACTION, ToolShape.OPAQUE);
    }

    /**
     * Every action class the tool's request must be authorized for: the face's primary class plus
     * the domains the operation also touches (move_file = delete + write).
     *
     * <p>Callers building a PolicyRequest for a tool must use this instead of
     * List.of(face.actionClass()) -- the latter drops the extra domains, and a dropped domain is a
     * dropped check.
     */
    public List<String> actionClassesOf(String tool) {
        Face face = faceOf(tool);
        List<String> extra = tool == null ? null : extraActionClasses.get(tool);
        if (extra == null || extra.isEmpty()) {
            return List.of(face.actionClass());
        }
        var classes = new java.util.LinkedHashSet<String>();
        classes.add(face.actionClass());
        classes.addAll(extra);
        return List.copyOf(classes);
    }

    /**
     * True for the action classes whose effect is a filesystem mutation: write (rewrite, truncate)
     * and delete (unlink). The protected-file ask tier (PLAN-0627) is keyed on this pair -- deleting
     * AGENTS.md must not be quieter than rewriting it.
     */
    public static boolean isMutationActionClass(String actionClass) {
        return ACTION_WRITE.equals(actionClass) || ACTION_DELETE.equals(actionClass);
    }

    public Optional<Face> configuredFace(String tool) {
        return Optional.ofNullable(tool == null ? null : faces.get(tool));
    }

    public Set<String> knownTools() {
        return faces.keySet();
    }

    /** Built-in action classes; callers may add their own (e.g. {@code db-migration}). */
    public static Set<String> builtinActionClasses() {
        return Set.of(ACTION_READ, ACTION_WRITE, ACTION_DELETE, ACTION_EXEC, ACTION_NETWORK,
                ACTION_CREDENTIAL_USE, ACTION_CREDENTIAL_REVEAL, ACTION_CREDENTIAL_MANAGE,
                ACTION_CREATE_ACCOUNT, ACTION_CREATE_TEMPLATE, ACTION_MANAGE_WORKSPACE_AGENTS, ACTION_SPAWN_AGENT,
                ACTION_CREATE_SCHEDULED_TASK, ACTION_MANAGE_SCHEDULED_TASK, ACTION_MANAGE_ROLES,
                // PLAN-0750 M1 (G1): the user-level create atom re-joins the action-class set in the
                // same batch as its catalog entry, its role seed and its Flyway rows — the vocabulary
                // is the evaluator's validation set, so a constant without this line is invisible.
                ACTION_CREATE_OWN_AGENT,
                ACTION_MEMORY_WRITE, ACTION_MEMORY_WRITE_SELF,
                // PLAN-0651 M1 (D51-26): management atoms. They join the built-in vocabulary because
                // it is the catalog's action-class set (PermissionAtomCatalog.actionAtoms() must stay
                // equal to it, see MemoryWriteAtomTest); they are not attached to any tool face.
                ACTION_MANAGE_AGENT_PRINCIPALS, ACTION_MANAGE_WORKSPACE_MEMBERS,
                // PLAN-0651 M2 T2.1: the P1 atoms join the action-class set in the same batch
                // (D51-36 — GrantIntersectionEvaluator snapshots this list, and
                // MemoryWriteAtomTest asserts actionAtoms() == builtinActionClasses()).
                ACTION_READ_INSTANCE_CONTENT, ACTION_WRITE_INSTANCE_CONTENT,
                ACTION_VIEW_SECRET_CONTENT, ACTION_MANAGE_SKILL_LIBRARY,
                ACTION_MANAGE_PROVIDER_CONNECTIONS, ACTION_USE_WORKSPACE_RUNTIME,
                ACTION_MANAGE_WORKSPACE_RUNTIME, ACTION_MANAGE_WORKSPACE_POLICY,
                // PLAN-0673 M2 (D-166): the subset-bypass atom joins the built-in action-class set
                // in the same batch (MemoryWriteAtomTest asserts actionAtoms() == this set).
                ACTION_GRANT_ANY_ATOM,
                // PLAN-0691 T1.3 (M1): the four plugin atoms join the action-class set in the same
                // batch as their catalog entries and their Flyway seed rows (V137). They are not
                // attached to any tool face: a plugin's tool face is created at bind time, so the
                // vocabulary entry is what the evaluator validates against.
                ACTION_PLUGIN_MANAGE, ACTION_PLUGIN_BIND, ACTION_PLUGIN_INVOKE, ACTION_PLUGIN_DATA,
                // D-928 / PLAN-0766 (task-158/159): the workspace-default write atom joins the
                // action-class set in the same batch as its catalog entry and its Flyway seed
                // rows (V153) — GrantIntersectionEvaluator validates against this vocabulary.
                ACTION_MANAGE_WORKSPACE_DEFAULT_CONFIG,
                // V156 / D-1019: the personal skill library write atom. Same batch as its catalog
                // entry, its label and its Flyway seed rows (V156 roles 1/2/3); the vocabulary is
                // what GrantIntersectionEvaluator validates a grant against.
                ACTION_MANAGE_PERSONAL_SKILLS,
                // task-229 / PLAN-0773 (V157): the two workspace write faces. Same batch as their
                // catalog entries, labels and seed rows — measured the hard way: a catalog entry
                // without its vocabulary line makes PresetGrantMaterializer throw
                // "Unknown actionClass: MANAGE_WORKSPACE_MCP" the moment a seeded role is
                // materialized, so this list is not decoration.
                ACTION_WRITE_WORKSPACE_CONTENT, ACTION_MANAGE_WORKSPACE_MCP,
                // PLAN-0773 M2-2 (V162): the three org-unit governance atoms join the action-class
                // set in the same batch as their catalog entries, labels and seed row (SUPER_ADMIN),
                // for the same mechanical reason V157 documents: a catalog entry without this line
                // makes PresetGrantMaterializer throw "Unknown actionClass" the moment a seeded role is
                // materialized, and MemoryWriteAtomTest asserts actionAtoms() == this set.
                ACTION_MANAGE_ORG_UNITS, ACTION_MANAGE_ORG_UNIT_MEMBERS, ACTION_READ_ORG_UNIT_MEMBERS,
                // task-188 MVP⑤ S2 (V172): the team-task board atom joins the action-class set in
                // the same batch as its catalog entry, label and seed rows — the same mechanical
                // reason V157/V162 document: GrantIntersectionEvaluator validates against this
                // vocabulary, and MemoryWriteAtomTest asserts actionAtoms() == this set.
                ACTION_TEAM_TASK_MANAGE,
                // task-108 (V178): the session-tier relaxation atom joins the action-class set in
                // the same batch as its catalog entry, label and seed rows — the same mechanical
                // reason V157/V162/V172 document: GrantIntersectionEvaluator validates against this
                // vocabulary, and MemoryWriteAtomTest asserts actionAtoms() == this set.
                ACTION_SESSION_PERMISSION_CONFIGURE,
                // task-1541 (V207): the session-config write face. Same batch as its catalog
                // entry, label and seed rows — GrantIntersectionEvaluator validates against this
                // vocabulary, and MemoryWriteAtomTest asserts actionAtoms() == this set.
                ACTION_MANAGE_SESSION_CONFIG,
                // D-2002 (task-1855): the Agent Owner governance vocabulary must be visible to
                // GrantIntersectionEvaluator before any role seed can reference it.
                ACTION_AGENT_OWNER_READ, ACTION_AGENT_GOVERNANCE_READ,
                ACTION_AGENT_OWNER_CONFIGURE, ACTION_AGENT_CONFIGURE,
                ACTION_AGENT_OWNER_STOP, ACTION_AGENT_LIFECYCLE_MANAGE,
                ACTION_AGENT_OWNER_TRANSFER, ACTION_AGENT_OWNER_BREAK_GLASS,
                ACTION_ANNOUNCEMENT_PUBLISH, ACTION_DECISION_PROPOSE,
                ACTION_DECISION_EFFECTIVE, ACTION_WORKSPACE_TASK_MANAGE,
                ACTION_CALENDAR_WRITE,
                // task-1708 (V227): the automation management faces. They are action atoms like
                // every other control-plane permission; the evaluator validates grants against
                // this set.
                ACTION_AUTOMATION_SELF_MANAGE, ACTION_AUTOMATION_MANAGE,
                ACTION_SCRATCHPAD_SELF_MANAGE, ACTION_SCRATCHPAD_ADMIN_READ,
                // task-1840 (V285): the imported-history browse/read pair. Search is metadata-only;
                // read is the explicit body-injection face. Both are default-granted to USER and
                // AGENT_USER because the catalog already narrows by workspace and viewer principal.
                ACTION_HARNESS_HISTORY_SEARCH, ACTION_HARNESS_HISTORY_READ,
                // task-835 (approval contract §2.3): approval authority is an atom, so the
                // vocabulary must know it before any evaluator can ask (action:approve, resource).
                ACTION_APPROVE,
                // task-935 / D-1935: clone authority is an atom, and Materializer validates through
                // this set; it is not attached to any tool face (spawn_agent is the face, clone is
                // an AND-ed condition on the self-spawn case).
                ACTION_CLONE);
    }

    /** PLAN-0496 #2: credential-namespace action classes (the three atoms share resource rules). */
    public static boolean isCredentialActionClass(String actionClass) {
        // task-835: grants/seeds carry the canonical `action:` prefix; the face mapping stays bare.
        String bare = AtomNames.bare(actionClass);
        return bare != null && bare.startsWith(CREDENTIAL_ACTION_PREFIX);
    }

    /** task-835: the approval atom, bare or canonical spelling. */
    public static boolean isApproveActionClass(String actionClass) {
        return ACTION_APPROVE.equals(AtomNames.bare(actionClass));
    }

    /**
     * PLAN-0496 #2/#4 (round-4): the canonical credential resource forms —
     * {@code credential:*} (wide grant) or {@code credential:<uuid>} (exact, lowercase
     * canonical form only). Partial globs such as {@code credential:ab*} are not part
     * of the namespace; uppercase uuid spellings are rejected at write time so a stored
     * atom can never fall out of every downstream comparison (all of them are
     * case-sensitive).
     */
    public static boolean isCanonicalCredentialResource(String resource) {
        if (resource == null || !resource.startsWith(CREDENTIAL_RESOURCE_PREFIX)) {
            return false;
        }
        if (CREDENTIAL_RESOURCE_WILDCARD.equals(resource)) {
            return true;
        }
        String candidate = resource.substring(CREDENTIAL_RESOURCE_PREFIX.length());
        try {
            UUID parsed = UUID.fromString(candidate);
            return parsed.toString().equals(candidate);
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    /** PLAN-0496 #4 (I2): requests must carry a concrete {@code credential:<uuid>}, never the wildcard. */
    public static boolean isConcreteCredentialResource(String resource) {
        return isCanonicalCredentialResource(resource) && !CREDENTIAL_RESOURCE_WILDCARD.equals(resource);
    }

    /**
     * PLAN-0496 #2 (0494 #11; round-4 keying fix): resource coverage used by write
     * boundaries and derivation — keyed by the atom's actionClass so a non-credential
     * atom with a {@code credential:}-prefixed resource keeps the legacy rule (the
     * namespace is bound to the credential atoms, not to the string prefix alone).
     * In the credential namespace the wide {@code credential:*} ceiling covers any
     * {@code credential:<id>} and exact ids are equal-only.
     *
     * <p><b>D-1561 (task-194): every other family delegates to the runtime evaluator.</b> The
     * authorization semantics SSOT is {@link LayeredPolicyResolver#matches}; this method used to
     * answer the exact-or-bare-{@code *} rule only, so a {@code <kind>:*} ceiling such as
     * {@code skill:*} reported a legitimate {@code skill:<id>} candidate as uncovered while the
     * runtime allowed it (over-strict => false rejects in template-to-principal derivation and in
     * the role-editor precheck). The credential family keeps its own stricter rule on purpose (a
     * partial glob such as {@code credential:ab*} is not part of that namespace); everything else
     * must agree with the evaluator, and {@code ResourceCoverageParityTest} fails with the
     * offending row whenever the two disagree.</p>
     */
    public static boolean resourceCovers(String actionClass, String ceilingResource, String candidateResource) {
        // task-870: `*` / path ceilings never imply MCP channel access.
        if (ResourceNamespaces.mcpChannelRequiresExplicitGrant(ceilingResource, candidateResource)) {
            return false;
        }
        if (isCredentialActionClass(actionClass) && candidateResource != null
                && candidateResource.startsWith(CREDENTIAL_RESOURCE_PREFIX)) {
            return CREDENTIAL_RESOURCE_WILDCARD.equals(ceilingResource)
                    || ceilingResource.equals(candidateResource);
        }
        // task-830: for a registered namespace the registry's declared matcher is the rule; other
        // shapes (bare paths, unregistered `workspace:` context keys) keep the shared path matcher.
        ResourceNamespaces.Matcher matcher = ResourceNamespaces.matcherOf(ceilingResource);
        if (matcher != null
                && ResourceNamespaces.namespaceOf(ceilingResource)
                .equals(ResourceNamespaces.namespaceOf(candidateResource))) {
            return ResourceNamespaces.matches(matcher, ceilingResource, candidateResource);
        }
        return LayeredPolicyResolver.matches(ceilingResource, candidateResource, ToolShape.STRUCTURED);
    }
}
