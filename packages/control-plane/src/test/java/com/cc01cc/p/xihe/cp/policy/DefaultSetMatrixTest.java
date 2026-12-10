package com.cc01cc.p.xihe.cp.policy;

import org.springframework.jdbc.core.JdbcTemplate;

import com.cc01cc.p.xihe.cp.support.TestWorkspaceCleanup;

import com.cc01cc.p.xihe.cp.integration.WorkspaceFixture;

import com.cc01cc.p.xihe.cp.AbstractReusableIntegrationTest;
import com.cc01cc.p.xihe.cp.auth.AuthResponse;
import com.cc01cc.p.xihe.cp.auth.AuthService;
import com.cc01cc.p.xihe.cp.auth.RegisterRequest;
import com.cc01cc.p.xihe.cp.policy.entity.GrantPreset;
import com.cc01cc.p.xihe.cp.policy.entity.GrantPresetBinding;
import com.cc01cc.p.xihe.cp.policy.repository.GrantPresetBindingRepository;
import com.cc01cc.p.xihe.cp.policy.repository.GrantPresetRepository;import com.cc01cc.p.xihe.cp.audit.entity.AuditLog;
import com.cc01cc.p.xihe.cp.policy.entity.AuthorizationGrant;
import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceRole;
import com.cc01cc.p.xihe.cp.audit.repository.AuditLogRepository;
import com.cc01cc.p.xihe.cp.policy.repository.AuthorizationGrantRepository;
import com.cc01cc.p.xihe.cp.auth.repository.UserRepository;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceRepository;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * PLAN-0407 T2.9 matrix, re-based on PLAN-0610 role materialization (W1a T1.5/T1.6).
 *
 * <p>The contract is unchanged — {@code USER} = 注册最小集, {@code ADMIN} = 全 allow 的一个集
 * including the PLAN-0496 credential atoms — but the storage shape moved: the set is no longer one
 * {@code source='default'} row, it is the union of {@code source='assigned'} rows (one row per atom,
 * V87 {@code uq_grants_role_atom}) produced by {@link PresetGrantMaterializer}. Capability atoms are
 * part of the role definition and are <b>not</b> materialized (design #23), which is why ADMIN's
 * action atoms (and not its capability atoms) appear in {@code grants}.</p>
 *
 * <p>Deliberately NOT duplicated here: bootstrap idempotency and concurrency
 * ({@code GrantDefaultBootstrapIntegrationTest}), scope isolation
 * ({@code GrantScopeIsolationIntegrationTest}), schema conformance
 * ({@code SpecFieldConformanceTest}), out-of-vocabulary fail-closed ({@code LookupAskGateTest}) and
 * HardGuard L0 counter-proofs ({@code HardGuardTest}).</p>
 */
class DefaultSetMatrixTest extends AbstractReusableIntegrationTest {

    @Autowired
    private JdbcTemplate jdbcTemplate;

    /**
     * spec §4.1 USER row / evidence matrix USER column: the five allow rows plus the BL-345 SELF
     * atom, the base PLUGIN_INVOKE and the PLAN-0750 M1 (G1) own-agent atom. credential atoms stay
     * denied.
     */
    private static final Set<String> USER_MATRIX = canonical(Set.of(
            "read", "write", "delete", "exec", "network",
            // BL-345 (user ruling 2026-11-06): every account may write memory of the principals
            // it owns; writing arbitrary subjects stays an owner/SUPER_ADMIN atom.
            "MEMORY_WRITE_SELF",
            // PLAN-0691 T1.3 (M1) spec B-4: invoking an already-bound BUILTIN plugin is in the base
            // set (install ≠ grant; a third-party plugin has no default at all).
            "PLUGIN_INVOKE",
            // PLAN-0750 M1 (G1, 2026-11-10): an ordinary account may create its own user-level
            // principal (owner = actor, no Workspace binding). Instance scope, agent-forbidden —
            // it is NOT the workspace tier (MANAGE_WORKSPACE_AGENTS) and not CREATE_ACCOUNT.
            "CREATE_OWN_AGENT",
            // V156 / D-1019 (task-221, 2026-11-12): every account owns a personal skill library, so
            // its write atom is in the registration default set. Instance-bindable only (decision
            // #27) — a workspace-scoped grant cannot carry it, and it never leaves the owner's own
            // library.
            "MANAGE_PERSONAL_SKILLS",
            // task-188 MVP⑤ (V172, 2026-11-18): the shared base set gained TEAM_TASK_MANAGE (the
            // session human owner directs the board by default), and the USER derivation carries
            // every base atom — so the registration default set now holds it too (9 -> 10).
            "TEAM_TASK_MANAGE",
            // task-1695: every member may propose a decision and write their own calendar.
            "DECISION_PROPOSE", "CALENDAR_WRITE",
            // task-1708: every human owns their automation subscriptions.
            "AUTOMATION_SELF_MANAGE",
            // task-2010 / D-2006: the single private notebook is a personal surface, so its
            // self-management atom is part of the registration default.
            "scratchpad.self_manage",
            // task-1840: imported-history search and explicit read are ordinary USER defaults;
            // workspace and viewer-principal filtering stays in the catalog.
            "harness_history.search", "harness_history.read"));

    /**
     * spec §4.1 ADMIN row / evidence matrix full-allow column: five rows plus the
     * PLAN-0496 three credential atoms (the legacy single `credential` word retired).
     */
    private static final Set<String> ADMIN_MATRIX = canonical(Set.of(
            "read", "write", "delete", "exec", "network",
            "credential_use", "credential_reveal", "credential_manage",
            // PLAN-0651 M1 (D51-26): the two faces that used to be an isInstanceAdmin() bypass.
            // These are action atoms and therefore materialize; workspace:admin does NOT (capability).
            "MANAGE_AGENT_PRINCIPALS", "MANAGE_WORKSPACE_MEMBERS",
            // PLAN-0651 M2 T2.1: the eight P1 atoms are part of the fixed instance-administrator
            // set (D51-27). 19 action atoms + these 8 = 27, plus GRANT_ANY_ATOM (PLAN-0673 M2,
            // D-166) = 28 (see SkillReadFaceTest for the count; BL-312 removed the former D8 atom
            // from the 20). MEMORY_WRITE_SELF (BL-345) is in USER's set above and therefore
            // inherited here.
            "READ_INSTANCE_CONTENT", "WRITE_INSTANCE_CONTENT", "VIEW_SECRET_CONTENT",
            "MANAGE_SKILL_LIBRARY", "MANAGE_PROVIDER_CONNECTIONS", "USE_WORKSPACE_RUNTIME",
            "MANAGE_WORKSPACE_RUNTIME", "MANAGE_WORKSPACE_POLICY",
            // D-168 (2026-11-05 user ruling) + migration V125: ADMIN administers roles/bindings, so
            // MANAGE_ROLES is part of its default set. The subset guard (PLAN-0673 M1) still bounds
            // what it can delegate, and GRANT_ANY_ATOM stays SUPER_ADMIN-only (D-166).
            "MANAGE_ROLES",
            // D-928 / PLAN-0766 (task-158 contract, migration V153): the shared workspace-default
            // layer write atom is part of the fixed instance-administrator set.
            "MANAGE_WORKSPACE_DEFAULT_CONFIG",
            // BL-345: ADMIN inherits the USER default set (SELF), but not MEMORY_WRITE (any subject).
            "MEMORY_WRITE_SELF",
            // PLAN-0691 T1.3 (M1): the four plugin atoms joined the vocabulary; ADMIN (the fixed
            // instance-administrator set) holds manage + bind, inherits invoke from USER's set, and
            // never holds PLUGIN_DATA (the data plane belongs to a binding, not to a person).
            "PLUGIN_MANAGE", "PLUGIN_BIND", "PLUGIN_INVOKE",
            // PLAN-0750 M1 (G1): ADMIN derives from USER_DEFAULT_ATOMS in the code catalog, so it
            // inherits the restored own-agent atom without a second literal.
            "CREATE_OWN_AGENT",
            // V156 / D-1019: the same derivation carries the personal-skill atom into ADMIN.
            "MANAGE_PERSONAL_SKILLS",
            // task-229 / PLAN-0773 (V157): the two workspace write faces. They join the fixed
            // instance-administrator set for the SAME reason the workspace-layer management atoms
            // above are there (MANAGE_WORKSPACE_POLICY / RUNTIME / PROVIDER_CONNECTIONS): an
            // instance administrator writes any workspace's configuration. Leaving them out would
            // REMOVE that ability, not "tighten" anything — the per-endpoint gate is what turns a
            // non-member into 404 and a read-only member into 403.
            "WRITE_WORKSPACE_CONTENT", "MANAGE_WORKSPACE_MCP",
            // task-188 MVP⑤ (V172): ADMIN's derivation passed USER_DEFAULT_ATOMS, so the new
            // TEAM_TASK_MANAGE base atom arrives the same way MANAGE_PERSONAL_SKILLS did — no
            // second literal, just inheritance (the measured parity gate forced the ADMIN seed,
            // so removing it would REMOVE the ability, not tighten it).
            "TEAM_TASK_MANAGE",
            // task-108 / D-1908 rev3 (V178): the session-relaxation atom joined the ADMIN seed
            // (SystemGrantPresetCatalog.java:262, migration V178:31-34), so the fixed
            // instance-administrator set grows by one more literal — same reasoning as V157/V172
            // above: the seed is what the role holds, and dropping it here would assert a set the
            // code no longer builds (V178:44-55 also backfills it onto existing ADMIN bindings).
            "session:permission:configure",
            "MANAGE_SESSION_CONFIG",
            // task-1695 (V223): ADMIN inherits DECISION_PROPOSE and CALENDAR_WRITE from USER and
            // adds the three administration faces below.
            "DECISION_PROPOSE", "CALENDAR_WRITE",
            "ANNOUNCEMENT_PUBLISH", "WORKSPACE_TASK_MANAGE", "DECISION_EFFECTIVE",
            // task-835 (approval contract §2.3, V183): ADMIN decides approvals. The grant carries
            // the request-scoped sentinel, so it covers exactly the resource of the request.
            "approve",
            // task-1708: ADMIN inherits SELF from USER and adds the workspace-wide manage atom.
            "AUTOMATION_SELF_MANAGE", "AUTOMATION_MANAGE",
            // task-2010 / D-2006: the personal notebook atom arrives through USER_DEFAULT_ATOMS.
            "scratchpad.self_manage",
            // task-1855 agent ownership: the fixed instance-administrator set holds the
            // governance, configure, lifecycle and break-glass faces; the owner-scoped faces
            // (owner read/configure/stop/transfer) stay with the owning human, not ADMIN.
            "AGENT_GOVERNANCE_READ", "AGENT_CONFIGURE", "AGENT_LIFECYCLE_MANAGE",
            "AGENT_OWNER_BREAK_GLASS",
            // task-1840: both atoms arrive through USER_DEFAULT_ATOMS.
            "harness_history.search", "harness_history.read"));

    /** spec §2.1: vocabulary members that never enter a built-in default set. */
    private static final List<String> OUT_OF_DEFAULT_VOCABULARY = List.of(
            "CREATE_ACCOUNT", "CREATE_TEMPLATE", "MANAGE_WORKSPACE_AGENTS", "SPAWN_AGENT");

    /** task-835: the reviewed matrices are written with the short atom body; grants carry `action:`. */
    private static Set<String> canonical(Set<String> atoms) {
        return atoms.stream().map(AtomNames::action)
                .collect(java.util.stream.Collectors.toUnmodifiableSet());
    }

    @Autowired
    private AuthService authService;

    @Autowired
    private GrantPresetRepository accessRoleRepository;

    @Autowired
    private GrantPresetBindingRepository accessRoleBindingRepository;

    @Autowired
    private PresetGrantMaterializer roleGrantMaterializer;

    @Autowired
    private AuthzContext authzContext;

    @Autowired
    private com.cc01cc.p.xihe.cp.workspace.service.WorkspaceService workspaceService;

    @Autowired
    private GrantAuthorizationService grantAuthorizationService;

    @Autowired
    private AuthorizationGrantRepository grantRepository;

    @Autowired
    private AuditLogRepository auditLogRepository;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private WorkspaceRepository workspaceRepository;

    @Autowired
    private WorkspaceFixture workspaceFixture;

    @Autowired
    private ObjectMapper objectMapper;

    private String userId;
    private String workspaceId;

    @AfterEach
    void cleanFixtures() {
        if (userId == null) {
            return;
        }
        UUID userUuid = UUID.fromString(userId);
        grantRepository.deleteAll(grantRepository.findBySubjectTypeAndSubjectId("user", userUuid));
        auditLogRepository.findByUserIdOrderByCreatedAtDesc(userId).stream()
                .filter(row -> "authorization_preset_grant_materialized".equals(row.getAction()))
                .map(AuditLog::getId)
                .forEach(auditLogRepository::deleteById);
        if (workspaceId != null) {
            UUID workspaceUuid = UUID.fromString(workspaceId);
            workspaceFixture.unbindWorkspace(workspaceUuid);
            TestWorkspaceCleanup.deleteWorkspace(jdbcTemplate, workspaceUuid);
        }
        userRepository.deleteById(userUuid);
    }

    /** spec §4.1 USER row + evidence matrix USER column, behaviorally re-checked by the evaluator. */
    @Test
    void registeredUserDefaultGrantMatchesSpec41AndTheEvidenceMatrixUserRow() {
        register();

        Set<String> userAtoms = materializedAtoms("user", UUID.fromString(userId));
        assertEquals(USER_MATRIX, userAtoms,
                "spec §4.1 USER row (注册最小集) and the evidence matrix USER column agree: "
                        + "read/write/delete/exec/network allow, credential absent");
        assertTrue(userAtoms.stream().noneMatch(actionClass -> actionClass.startsWith("credential_")),
                "evidence matrix: credential = deny for USER, so no credential atom may exist "
                        + "(未列即 deny, spec §2.1)");
        assertCanonicalAtoms("user", UUID.fromString(userId));

        for (String actionClass : USER_MATRIX) {
            assertTrue(grantAuthorizationService.allowsUserOnly(request(actionClass, "notes/today.md")),
                    "behavioral: the evaluator allows " + actionClass
                            + " on an own-workspace resource (evidence matrix USER column)");
        }
        assertTrue(grantAuthorizationService.allowsUserOnly(request("read", "projects/2026/notes.md")),
                "spec §3.1: a missing resource field means '*', so a nested own-workspace "
                        + "path still evaluates allow");
        assertFalse(grantAuthorizationService.allowsUserOnly(
                        request("credential_use", "credential:" + UUID.randomUUID())),
                "evidence matrix V12 zero-over-privilege sample: credential stays denied "
                        + "for the default USER grant (PLAN-0496 atoms)");
    }

    /**
     * spec §4.1 ADMIN row + evidence matrix full-allow column, incl. the credential behavior.
     *
     * <p>PLAN-0610 W1b T1.9: the bootstrap admin is seeded with the SUPER_ADMIN instance binding
     * (invariant I1), so the ADMIN matrix is verified through an explicit ADMIN binding instead of
     * the seeded account — that keeps this assertion about the role, not about the seed.</p>
     */
    @Test
    void adminRoleBindingMatchesSpec41AndTheEvidenceMatrixFullAllowColumn() {
        register();
        UUID userUuid = UUID.fromString(userId);
        GrantPreset adminRole = accessRoleRepository.findByName(SystemGrantPresetCatalog.ADMIN)
                .orElseThrow();
        accessRoleBindingRepository.deleteAll(
                accessRoleBindingRepository.findBySubjectTypeAndSubjectId("user", userUuid));
        accessRoleBindingRepository.save(new GrantPresetBinding(adminRole.getId(), "user", userUuid,
                AccessScope.INSTANCE, null, userUuid));
        roleGrantMaterializer.materializeSubject("user", userUuid, userUuid, null);

        Set<String> adminAtoms = materializedAtoms("user", userUuid);
        assertEquals(ADMIN_MATRIX, adminAtoms,
                "spec §4.1 ADMIN row = 全 allow 的一个集: five rows plus the PLAN-0496 credential "
                        + "atoms and the PLAN-0651 management atoms (agent principals/members)");
        assertMcpCeiling("user", userUuid);
        assertApproveSentinel("user", userUuid);
        assertCanonicalAtoms("user", userUuid);
        assertFalse(adminAtoms.contains(AtomNames.action("SPAWN_AGENT")),
                "spec §2.1: SPAWN_AGENT stays out of the ADMIN set");
        assertFalse(adminAtoms.contains(PermissionAtomCatalog.CAP_INSTANCE_ADMIN),
                "PLAN-0610 #23: capability atoms are authorities, never grant rows");
        assertTrue(authzContext.isInstanceAdmin(userUuid),
                "the ADMIN role's instance:admin atom resolves as cap:instance:admin");
        assertFalse(authzContext.isInstanceSuper(userUuid), "ADMIN is not SUPER_ADMIN");

        String adminUserId = userUuid.toString();
        workspaceFixture.bindWorkspaceRole(workspaceId, adminUserId, WorkspaceRole.MEMBER);
        assertTrue(grantAuthorizationService.allowsUserOnly(new PolicyRequest(
                        "probe_tool", List.of("credential_use"), List.of("credential:" + UUID.randomUUID()),
                        ToolShape.STRUCTURED, adminUserId, workspaceId, null, null, null)),
                "behavioral: the ADMIN set (credential_use@credential:*) covers a concrete "
                        + "credential id (evidence matrix ADMIN column, PLAN-0496 #2)");
        assertFalse(grantAuthorizationService.allowsUserOnly(new PolicyRequest(
                        "probe_tool", List.of("SPAWN_AGENT"), List.of("*"),
                        ToolShape.STRUCTURED, adminUserId, workspaceId, null, null, null)),
                "spec §2.1: even the full-allow ADMIN set denies SPAWN_AGENT (无 grant 在 approval 之前拒绝)");
    }

    /** PLAN-0610 W1b T1.9: the bootstrap admin holds SUPER_ADMIN (all action atoms). */
    @Test
    void seededAdminIsSuperAdminWithEveryActionAtom() {
        User admin = userRepository.findByEmail("admin@xihe.local").orElseThrow();
        assertEquals(new LinkedHashSet<>(PermissionAtomCatalog.actionAtoms()),
                materializedAtoms("user", admin.getId()),
                "SUPER_ADMIN materializes all action atoms (17 since PLAN-0629 MEMORY_WRITE)");
        assertTrue(authzContext.isInstanceSuper(admin.getId()),
                "and resolves cap:instance:super from the seeded binding");
    }

    /** spec §3.1/§2.1 未列即 deny: vocabulary classes absent from the grant evaluate deny. */
    @Test
    void unlistedInVocabularyActionClassesAreDeniedByTheDefaultGrant() {
        register();
        assertTrue(ToolFaceRegistry.builtinActionClasses().containsAll(OUT_OF_DEFAULT_VOCABULARY),
                "these action classes are inside the permission vocabulary (spec §2.1), so their "
                        + "deny must come from 未列即 deny rather than a vocabulary miss");

        // PLAN-0610 W3-3: registration also creates a personal workspace and binds the creator to
        // WS_OWNER, which legitimately carries MANAGE_WORKSPACE_AGENTS *in that workspace*. The
        // default-set claim is about what the USER tier grants anywhere, so probe a workspace the
        // subject does not own.
        String foreignWorkspaceId = foreignWorkspaceId();
        for (String actionClass : OUT_OF_DEFAULT_VOCABULARY) {
            assertFalse(grantAuthorizationService.allowsUserOnly(
                            request(actionClass, "*", foreignWorkspaceId)),
                    "spec §3.1: permissions carry no effect; an in-vocabulary action class the "
                            + "default grant does not list is denied: " + actionClass);
        }
        assertTrue(grantAuthorizationService.allowsUserOnly(request("read", "notes/today.md")),
                "control: the listed classes of the same grant still evaluate allow");
    }

    /** spec §3.1/G1: other sources still union with the materialized role rows. */
    @Test
    void extraSourceAtomsUnionWithTheMaterializedRoleRows() {
        register();
        UUID userUuid = UUID.fromString(userId);
        assertEquals(USER_MATRIX.size(), roleRows("user", userUuid).size(),
                "PLAN-0610: one materialized row per atom (uq_grants_role_atom)");
        String credentialId = "credential:" + UUID.randomUUID();
        assertFalse(grantAuthorizationService.allowsUserOnly(request("credential_use", credentialId)),
                "control: the default matrix alone carries no credential");

        User admin = userRepository.findByEmail("admin@xihe.local").orElseThrow();
        AuthorizationGrant snapshot = new AuthorizationGrant();
        snapshot.setId(UUID.randomUUID());
        snapshot.setSubjectType("user");
        snapshot.setSubjectId(userUuid);
        snapshot.setGranterType("user");
        snapshot.setGranterId(admin.getId());
        // PLAN-0610 T1.6: `template` is one of the union sources; the retired `direct` source is
        // no longer read (T1.13 moves credential bindings to `credential_binding`).
        snapshot.setSource(GrantSources.TEMPLATE);
        snapshot.setScopeType(AccessScope.INSTANCE);
        ArrayNode permissions = objectMapper.createArrayNode();
        ObjectNode credentialAtom = objectMapper.createObjectNode();
        credentialAtom.put("actionClass", "credential_use");
        credentialAtom.put("resource", credentialId);
        permissions.add(credentialAtom);
        snapshot.setPermissions(permissions);
        grantRepository.save(snapshot);

        assertEquals(USER_MATRIX.size(), roleRows("user", userUuid).size(),
                "an extra source must not create additional role rows");
        assertTrue(grantAuthorizationService.allowsUserOnly(request("credential_use", credentialId)),
                "G1: the current permission set is the union of all evaluation sources; the "
                        + "source label carries no precedence");
        assertTrue(grantAuthorizationService.allowsUserOnly(request("read", "notes/today.md")),
                "the role rows still grant the USER classes after the extra source is added");
        assertFalse(grantAuthorizationService.allowsUserOnly(request("SPAWN_AGENT", "*")),
                "the extra source only widened credential_use, never SPAWN_AGENT");
    }

    private void register() {
        // PLAN-0470 #25: reproduces the AuthController register orchestration.
        com.cc01cc.p.xihe.cp.auth.entity.User user = authService.registerUser(new RegisterRequest(
                "default-matrix-" + UUID.randomUUID() + "@test.com", "matrix-test-password",
                "Default matrix test"));
        AuthResponse registered = authService.issueTokens(user, workspaceFixture.createOwnedWorkspace("Fixture Workspace", user.getId().toString()).getId().toString());
        userId = registered.getUser().getId();
        workspaceId = registered.getWorkspaceId();
    }

    /**
     * The subject's <b>instance-tier</b> materialized rows. PLAN-0610 W3-3 registers a personal
     * workspace, whose WS_OWNER binding also materializes rows for the same user; this matrix is
     * about the instance default set, so the workspace scope is excluded here and covered by the
     * workspace-binding tests.
     */
    private List<AuthorizationGrant> roleRows(String subjectType, UUID subjectId) {
        return grantRepository.findBySubjectTypeAndSubjectIdAndSource(subjectType, subjectId,
                        GrantSources.ASSIGNED).stream()
                .filter(grant -> AccessScope.INSTANCE.equals(grant.getScopeType()))
                .toList();
    }

    private Set<String> materializedAtoms(String subjectType, UUID subjectId) {
        Set<String> atoms = new LinkedHashSet<>();
        for (AuthorizationGrant grant : roleRows(subjectType, subjectId)) {
            for (JsonNode atom : grant.getPermissions()) {
                atoms.add(atom.get("actionClass").asText());
            }
        }
        return atoms;
    }

    /** spec §2.1: atoms are {actionClass[, resource]} only — no effect/priority/locked fields. */
    private void assertCanonicalAtoms(String subjectType, UUID subjectId) {
        Set<String> allowedFields = Set.of("actionClass", "resource");
        for (AuthorizationGrant grant : grantRows(subjectType, subjectId)) {
            for (JsonNode atom : grant.getPermissions()) {
                Set<String> fields = new LinkedHashSet<>();
                atom.propertyNames().forEach(fields::add);
                assertTrue(allowedFields.containsAll(fields),
                        "permission atoms carry only {actionClass, resource}: " + atom);
                JsonNode resource = atom.get("resource");
                String actionClass = atom.get("actionClass").asText();
                boolean canonical;
                if (ToolFaceRegistry.isCredentialActionClass(actionClass)) {
                    canonical = resource != null
                            && ToolFaceRegistry.isCanonicalCredentialResource(resource.asText());
                } else if (ToolFaceRegistry.isApproveActionClass(actionClass)) {
                    // task-835: approve is scoped to the request's own resource (never `*`).
                    canonical = resource != null
                            && ResourceNamespaces.isRequestResource(resource.asText());
                } else {
                    // task-870 / D-1921: a registered namespace may carry its `ns:*` ceiling
                    // (mcp:*, skill:*); anything else must stay the bare wildcard.
                    canonical = resource == null || "*".equals(resource.asText())
                            || isRegisteredCeiling(resource.asText());
                }
                assertTrue(canonical,
                        "atom carries a canonical resource (spec §3.1 / PLAN-0496 #2): " + atom);
            }
        }
    }

    /** True for `ns:*` where `ns` is a registered, grantable namespace (mcp, skill, …). */
    private static boolean isRegisteredCeiling(String resource) {
        String namespace = ResourceNamespaces.namespaceOf(resource);
        return namespace != null
                && ResourceNamespaces.WILDCARD.equals(ResourceNamespaces.valueOf(resource))
                && ResourceNamespaces.grantabilityOf(resource)
                        == ResourceNamespaces.Grantability.GRANTABLE;
    }

    /** task-870 / V184: the ADMIN set carries every `mcp:*` ceiling atom from the code catalog. */
    private void assertMcpCeiling(String subjectType, UUID subjectId) {
        Set<String> expected = new LinkedHashSet<>();
        for (SystemGrantPresetCatalog.AtomRef atom : SystemGrantPresetCatalog.mcpCeilingAtoms()) {
            expected.add(atom.actionClass() + " @" + atom.resourcePattern());
        }
        Set<String> actual = materializedAtomPairs(subjectType, subjectId);
        assertTrue(actual.containsAll(expected),
                "V184 mcp:* ceiling atoms are part of the ADMIN seed: missing "
                        + difference(expected, actual));
    }

    /** task-835 / V183: approve is seeded with the request-scoped sentinel, never `*`. */
    private void assertApproveSentinel(String subjectType, UUID subjectId) {
        Set<String> actual = materializedAtomPairs(subjectType, subjectId);
        String approve = AtomNames.action("approve") + " @"
                + ResourceNamespaces.REQUEST_RESOURCE;
        assertTrue(actual.contains(approve),
                "V183 approve atom is request-scoped (`$request`), not `*`: " + actual);
    }

    private Set<String> materializedAtomPairs(String subjectType, UUID subjectId) {
        Set<String> pairs = new LinkedHashSet<>();
        for (AuthorizationGrant grant : roleRows(subjectType, subjectId)) {
            for (JsonNode atom : grant.getPermissions()) {
                JsonNode resource = atom.get("resource");
                pairs.add(atom.get("actionClass").asText()
                        + (resource == null ? "" : " @" + resource.asText()));
            }
        }
        return pairs;
    }

    private static Set<String> difference(Set<String> expected, Set<String> actual) {
        Set<String> missing = new LinkedHashSet<>(expected);
        missing.removeAll(actual);
        return missing;
    }

    /** Every evaluation source of the subject, used by the canonical-atom assertion. */
    private List<AuthorizationGrant> grantRows(String subjectType, UUID subjectId) {
        return grantRepository.findBySubjectTypeAndSubjectId(subjectType, subjectId).stream()
                .filter(grant -> GrantSources.EVALUATION_SOURCES.contains(grant.getSource()))
                .filter(grant -> AccessScope.INSTANCE.equals(grant.getScopeType()))
                .toList();
    }

    private PolicyRequest request(String actionClass, String resource) {
        return request(actionClass, resource, workspaceId);
    }

    private PolicyRequest request(String actionClass, String resource, String probeWorkspaceId) {
        return new PolicyRequest("probe_tool", List.of(actionClass), List.of(resource),
                ToolShape.STRUCTURED, userId, probeWorkspaceId, null, null, null);
    }

    /** A workspace owned by someone else (the subject is not a member). */
    private String foreignWorkspaceId() {
        User other = userRepository.saveAndFlush(new User("matrix-foreign-" + UUID.randomUUID() + "@test.com", "hash",
                "Matrix foreign owner"));
        return workspaceFixture.createOwnedWorkspace("Matrix foreign workspace", other.getId().toString())
                .getId().toString();
    }
}

