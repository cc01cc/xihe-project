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

class DefaultSetMatrixTest extends AbstractReusableIntegrationTest {
    @Autowired
    private JdbcTemplate jdbcTemplate;
    private static final Set<String> USER_MATRIX = canonical(Set.of(
            "read", "write", "delete", "exec", "network",
            "MEMORY_WRITE_SELF",
            "PLUGIN_INVOKE",
            "CREATE_OWN_AGENT",
            "MANAGE_PERSONAL_SKILLS",
            "TEAM_TASK_MANAGE",
            "DECISION_PROPOSE", "CALENDAR_WRITE",
            "AUTOMATION_SELF_MANAGE",
            "scratchpad.self_manage",
            "harness_history.search", "harness_history.read"));
    private static final Set<String> ADMIN_MATRIX = canonical(Set.of(
            "read", "write", "delete", "exec", "network",
            "credential_use", "credential_reveal", "credential_manage",
            "MANAGE_AGENT_PRINCIPALS", "MANAGE_WORKSPACE_MEMBERS",
            "READ_INSTANCE_CONTENT", "WRITE_INSTANCE_CONTENT", "VIEW_SECRET_CONTENT",
            "MANAGE_SKILL_LIBRARY", "MANAGE_PROVIDER_CONNECTIONS", "USE_WORKSPACE_RUNTIME",
            "MANAGE_WORKSPACE_RUNTIME", "MANAGE_WORKSPACE_POLICY",
            "MANAGE_ROLES",
            "MANAGE_WORKSPACE_DEFAULT_CONFIG",
            "MEMORY_WRITE_SELF",
            "PLUGIN_MANAGE", "PLUGIN_BIND", "PLUGIN_INVOKE",
            "CREATE_OWN_AGENT",
            "MANAGE_PERSONAL_SKILLS",
            "WRITE_WORKSPACE_CONTENT", "MANAGE_WORKSPACE_MCP",
            "TEAM_TASK_MANAGE",
            "session:permission:configure",
            "MANAGE_SESSION_CONFIG",
            "DECISION_PROPOSE", "CALENDAR_WRITE",
            "ANNOUNCEMENT_PUBLISH", "WORKSPACE_TASK_MANAGE", "DECISION_EFFECTIVE",
            "approve",
            "AUTOMATION_SELF_MANAGE", "AUTOMATION_MANAGE",
            "scratchpad.self_manage",
            "AGENT_GOVERNANCE_READ", "AGENT_CONFIGURE", "AGENT_LIFECYCLE_MANAGE",
            "AGENT_OWNER_BREAK_GLASS",
            "harness_history.search", "harness_history.read"));
    private static final List<String> OUT_OF_DEFAULT_VOCABULARY = List.of(
            "CREATE_ACCOUNT", "CREATE_TEMPLATE", "MANAGE_WORKSPACE_AGENTS", "SPAWN_AGENT");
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
    @Test
    void seededAdminIsSuperAdminWithEveryActionAtom() {
        User admin = userRepository.findByEmail("admin@xihe.local").orElseThrow();
        assertEquals(new LinkedHashSet<>(PermissionAtomCatalog.actionAtoms()),
                materializedAtoms("user", admin.getId()),
                "SUPER_ADMIN materializes all action atoms (17 since PLAN-0629 MEMORY_WRITE)");
        assertTrue(authzContext.isInstanceSuper(admin.getId()),
                "and resolves cap:instance:super from the seeded binding");
    }
    @Test
    void unlistedInVocabularyActionClassesAreDeniedByTheDefaultGrant() {
        register();
        assertTrue(ToolFaceRegistry.builtinActionClasses().containsAll(OUT_OF_DEFAULT_VOCABULARY),
                "these action classes are inside the permission vocabulary (spec §2.1), so their "
                        + "deny must come from 未列即 deny rather than a vocabulary miss");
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
        com.cc01cc.p.xihe.cp.auth.entity.User user = authService.registerUser(new RegisterRequest(
                "default-matrix-" + UUID.randomUUID() + "@test.com", "matrix-test-password",
                "Default matrix test"));
        AuthResponse registered = authService.issueTokens(user, workspaceFixture.createOwnedWorkspace("Fixture Workspace", user.getId().toString()).getId().toString());
        userId = registered.getUser().getId();
        workspaceId = registered.getWorkspaceId();
    }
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
                    canonical = resource != null
                            && ResourceNamespaces.isRequestResource(resource.asText());
                } else {
                    canonical = resource == null || "*".equals(resource.asText())
                            || isRegisteredCeiling(resource.asText());
                }
                assertTrue(canonical,
                        "atom carries a canonical resource (spec §3.1 / PLAN-0496 #2): " + atom);
            }
        }
    }
    private static boolean isRegisteredCeiling(String resource) {
        String namespace = ResourceNamespaces.namespaceOf(resource);
        return namespace != null
                && ResourceNamespaces.WILDCARD.equals(ResourceNamespaces.valueOf(resource))
                && ResourceNamespaces.grantabilityOf(resource)
                        == ResourceNamespaces.Grantability.GRANTABLE;
    }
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
    private String foreignWorkspaceId() {
        User other = userRepository.saveAndFlush(new User("matrix-foreign-" + UUID.randomUUID() + "@test.com", "hash",
                "Matrix foreign owner"));
        return workspaceFixture.createOwnedWorkspace("Matrix foreign workspace", other.getId().toString())
                .getId().toString();
    }
}
