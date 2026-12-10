package com.cc01cc.p.xihe.cp.auth;

import com.cc01cc.p.xihe.cp.support.TestWorkspaceCleanup;

import com.cc01cc.p.xihe.cp.integration.WorkspaceFixture;

import com.cc01cc.p.xihe.cp.AbstractIntegrationTest;
import com.cc01cc.p.xihe.cp.policy.entity.AuthorizationGrant;
import com.cc01cc.p.xihe.cp.audit.entity.AuditLog;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.workspace.entity.Workspace;
import com.cc01cc.p.xihe.cp.files.ChatAttachmentService;
import com.cc01cc.p.xihe.cp.files.dto.BatchUploadResult;
import com.cc01cc.p.xihe.cp.policy.GrantAuthorizationService;
import com.cc01cc.p.xihe.cp.policy.GrantDefaultService;
import com.cc01cc.p.xihe.cp.policy.GrantSources;
import com.cc01cc.p.xihe.cp.policy.SystemGrantPresetCatalog;
import com.cc01cc.p.xihe.cp.policy.PermissionAtomCatalog;
import com.cc01cc.p.xihe.cp.policy.PolicyContext;
import com.cc01cc.p.xihe.cp.policy.PolicyEngine;
import com.cc01cc.p.xihe.cp.policy.PolicyRequest;
import com.cc01cc.p.xihe.cp.policy.ToolFaceRegistry;
import com.cc01cc.p.xihe.cp.policy.ToolShape;
import com.cc01cc.p.xihe.cp.config.service.ImportService;
import com.cc01cc.p.xihe.cp.audit.repository.AuditLogRepository;
import com.cc01cc.p.xihe.cp.policy.repository.AuthorizationGrantRepository;
import com.cc01cc.p.xihe.cp.chat.repository.MessageRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionRepository;
import com.cc01cc.p.xihe.cp.auth.repository.UserRepository;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * PLAN-0610 W1a: the bootstrap paths of {@link GrantDefaultService}, re-based on role
 * materialization.
 *
 * <p>What changed versus PLAN-0470/PLAN-0580 and what is still frozen:</p>
 *
 * <ul>
 *   <li>the user set is materialized as one {@code source='assigned'} row per atom (V87
 *       {@code uq_grants_role_atom}) instead of one {@code source='default'} row;</li>
 *   <li>the Session/principal default snapshot moved to {@code source='agent_default'} and is
 *       still written once, frozen, and never reconciled by the materializer (round-2 P1-1);</li>
 *   <li>a Session is still created without an Agent snapshot (PLAN-0374 T2.7) and the snapshot
 *       only appears through an explicit {@code ensureAgentSessionDefault} call;</li>
 *   <li>exactly one audit row per materialization change and one per Agent snapshot — the
 *       concurrent-ensure case still yields one of each.</li>
 * </ul>
 */
class GrantDefaultBootstrapIntegrationTest extends AbstractIntegrationTest {

    /**
     * spec §4.1 USER row: the five allow classes. PLAN-0622 D8 formerly appended
     * {@code CREATE_OWN_AGENT}; BL-312 (user ruling 2026-11-09) removed that atom from the
     * vocabulary and from the seed, so the expectation is the five allow classes only.
     * Later additions to the same expectation (MEMORY_WRITE_SELF, PLUGIN_INVOKE) are appended in
     * {@link #userDefaultAtoms()} with their own rulings, not here.
     */
    private static final List<String> USER_ALLOW_ATOMS = List.of(
            ToolFaceRegistry.ACTION_READ, ToolFaceRegistry.ACTION_WRITE,
            ToolFaceRegistry.ACTION_DELETE, ToolFaceRegistry.ACTION_EXEC,
            ToolFaceRegistry.ACTION_NETWORK).stream()
            .map(com.cc01cc.p.xihe.cp.policy.AtomNames::action)
            .toList();

    /**
     * PLAN-0750 M1 (G1 = (1a), user ruling 2026-11-10): the own-agent create atom is back with new
     * user-level semantics (owner = actor, no Workspace binding). BL-312's removal is superseded —
     * the atom is a catalog member again, so the probes below assert presence, not fail-closed.
     */
    private static final String OWN_AGENT_ATOM = "action:CREATE_OWN_AGENT";

    private static final Set<String> USER_DEFAULT_ATOMS = userDefaultAtoms();

    private static Set<String> userDefaultAtoms() {
        Set<String> atoms = new LinkedHashSet<>(USER_ALLOW_ATOMS);
        // V129/V130 (BL-345/BL-349, 2026-11-06) added MEMORY_WRITE_SELF to the human USER default;
        // the atom is agent-forbidden, so it never applies to agent subjects.
        atoms.add("MEMORY_WRITE_SELF");
        // PLAN-0691 T1.3 (M1, spec B-4): SystemGrantPresetCatalog.BASE_ATOMS also carries PLUGIN_INVOKE
        // — invoking an already-bound builtin plugin belongs to the base set every non-viewer role
        // carries, so the USER default carries it too. It is the only plugin atom an agent may hold;
        // WS_VIEWER stays out on purpose (invocation executes a tool face).
        atoms.add(ToolFaceRegistry.ACTION_PLUGIN_INVOKE);
        // PLAN-0750 M1 (G1): an ordinary account may create its own user-level principal, so the
        // registration default set carries the own-agent atom again (instance scope, agent-forbidden).
        atoms.add(OWN_AGENT_ATOM);
        // V156 / D-1019 (task-221, 2026-11-12): every account owns a personal skill library, so its
        // write atom joined the registration default set. MEASURED (task-229): this expectation was
        // left at eight atoms when V156 landed, so this class had been red since `7b2d0322`
        // (2026-11-12) — a pre-existing red, not something task-229 introduced (task-229 adds no
        // atom to the USER default set).
        atoms.add(ToolFaceRegistry.ACTION_MANAGE_PERSONAL_SKILLS);
        // task-188 MVP⑤ (V172, 2026-11-18): the shared BASE_ATOMS gained TEAM_TASK_MANAGE and the
        // catalog seeds it onto USER (design §3: the session human owner directs the board by
        // default). It is in neither the forbidden nor the instance-only list, so the USER default
        // materialization — which mirrors the catalog seed — carries it (9 -> 10).
        atoms.add(ToolFaceRegistry.ACTION_TEAM_TASK_MANAGE);
        // Existing USER defaults also carry collaboration/automation self-service faces; V237 adds
        // Scratchpad self-management to the same default set, matching PermissionCatalogData.
        atoms.add(ToolFaceRegistry.ACTION_DECISION_PROPOSE);
        atoms.add(ToolFaceRegistry.ACTION_CALENDAR_WRITE);
        atoms.add(ToolFaceRegistry.ACTION_AUTOMATION_SELF_MANAGE);
        atoms.add(ToolFaceRegistry.ACTION_SCRATCHPAD_SELF_MANAGE);
        // task-1840: the imported-harness-history browse/search faces are ordinary
        // workspace-filtered account reads, so BASE_ATOMS carries both and the USER default
        // materializes them. Keep this expectation equal to PermissionCatalogData.USER_DEFAULT_ATOMS.
        atoms.add(ToolFaceRegistry.ACTION_HARNESS_HISTORY_SEARCH);
        atoms.add(ToolFaceRegistry.ACTION_HARNESS_HISTORY_READ);
        // task-835: grants carry the canonical `action:` prefix; the expectation must too.
        return atoms.stream().map(com.cc01cc.p.xihe.cp.policy.AtomNames::action)
                .collect(java.util.stream.Collectors.toUnmodifiableSet());
    }

    @Autowired
    private WorkspaceFixture workspaceFixture;

    private static final String MATERIALIZED_ACTION = "authorization_preset_grant_materialized";
    private static final String AGENT_DEFAULT_ACTION = "authorization_agent_default_grant_created";

    @Autowired
    private AuthService authService;

    @Autowired
    private com.cc01cc.p.xihe.cp.workspace.service.WorkspaceService workspaceService;

    @Autowired
    private GrantDefaultService grantDefaultService;

    @Autowired
    private ImportService importService;

    @Autowired
    private com.cc01cc.p.xihe.cp.chat.service.SessionService sessionService;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private SessionRepository sessionRepository;

    @Autowired
    private MessageRepository messageRepository;

    @Autowired
    private AuthorizationGrantRepository grantRepository;

    @Autowired
    private ChatAttachmentService chatAttachmentService;

    @Autowired
    private AuditLogRepository auditLogRepository;

    @Autowired
    private WorkspaceRepository workspaceRepository;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private GrantAuthorizationService grantAuthorizationService;

    @Autowired
    private PolicyEngine policyEngine;

    private String userId;
    private String workspaceId;
    private String sessionId;
    private UUID foreignWorkspaceId;
    private final List<UUID> grantIds = new ArrayList<>();
    private final List<UUID> auditIds = new ArrayList<>();
    private final List<UUID> importedSessionIds = new ArrayList<>();

    @Autowired
    private org.springframework.transaction.support.TransactionTemplate cleanTransaction;

    @AfterEach
    void cleanFixtures() {
        cleanTransaction.executeWithoutResult(status -> cleanup());
    }

    private void cleanup() {
        if (sessionId != null) {
            chatAttachmentService.deleteSessionAttachments(sessionId);
            jdbc.update("DELETE FROM grants WHERE subject_type = ? AND subject_id = ?",
                    "agent", UUID.fromString(sessionId));
            jdbc.update("DELETE FROM sessions WHERE id = ?", UUID.fromString(sessionId));
        }
        for (UUID importedSessionId : importedSessionIds) {
            jdbc.update("DELETE FROM grants WHERE subject_type = ? AND subject_id = ?",
                    "agent", importedSessionId);
            // The import fixture lists the intentionally rolled-back chat too. A JDBC delete is
            // idempotent; JPA deleteById would schedule a delete for a row that no longer exists.
            jdbc.update("DELETE FROM sessions WHERE id = ?", importedSessionId);
        }
        if (userId != null) {
            jdbc.update("DELETE FROM grants WHERE subject_type = ? AND subject_id = ?",
                    "user", UUID.fromString(userId));
            jdbc.update("DELETE FROM audit_logs WHERE user_id = ? AND action = ?",
                    UUID.fromString(userId), MATERIALIZED_ACTION);
        }
        // Raw deletes stay idempotent when a grant/audit was already removed by an earlier step.
        new java.util.LinkedHashSet<>(grantIds)
                .forEach(id -> jdbc.update("DELETE FROM grants WHERE id = ?", id));
        new java.util.LinkedHashSet<>(auditIds)
                .forEach(id -> jdbc.update("DELETE FROM audit_logs WHERE id = ?", id));
        if (workspaceId != null) {
            TestWorkspaceCleanup.deleteWorkspace(jdbc, UUID.fromString(workspaceId));
        }
        if (foreignWorkspaceId != null) {
            TestWorkspaceCleanup.deleteWorkspace(jdbc, foreignWorkspaceId);
            foreignWorkspaceId = null;
        }
        if (userId != null) {
            // V239 moved chat attachments to CP-owned files; the retired attachment rows are
            // soft-deleted, so the owner row still has an FK until the file rows are removed.
            jdbc.update("DELETE FROM files WHERE owner_user_id = ?", UUID.fromString(userId));
            userRepository.deleteById(UUID.fromString(userId));
        }
        // The fixture fields outlive a single cleanup pass; clearing them keeps @AfterEach
        // idempotent when a test did not create every fixture row.
        sessionId = null;
        userId = null;
        workspaceId = null;
        importedSessionIds.clear();
        grantIds.clear();
        auditIds.clear();
    }

    /** PLAN-0470 #25: reproduces the AuthController register orchestration for fixtures. */
    private AuthResponse register(RegisterRequest request) {
        User user = authService.registerUser(request);
        return authService.issueTokens(user, workspaceFixture.createOwnedWorkspace("Fixture Workspace", user.getId().toString()).getId().toString());
    }

    @Test
    void userAndRootSessionCreationMaterializeAuditedDefaultGrantsIdempotently() {
        AuthResponse registered = register(new RegisterRequest(
                "grant-default-" + UUID.randomUUID() + "@test.com", "grant-test-password", "Grant test"));
        userId = registered.getUser().getId();
        workspaceId = registered.getWorkspaceId();
        User user = userRepository.findById(UUID.fromString(userId)).orElseThrow();
        User seededAdmin = userRepository.findByEmail("admin@xihe.local").orElseThrow();

        // PLAN-0610 W1b T1.9: DataSeeder seeds the SUPER_ADMIN instance binding (invariant I1), so
        // the bootstrap admin materializes every action atom of the vocabulary — which is 33 again
        // since PLAN-0750 M1 (G1) restored the own-agent atom — instead of ADMIN's set.
        Set<String> seededAdminAtoms = roleAtoms("user", seededAdmin.getId());
        List<AuthorizationGrant> seededAdminRows = roleRows("user", seededAdmin.getId());
        assertEquals(new LinkedHashSet<>(PermissionAtomCatalog.actionAtoms()), seededAdminAtoms,
                "the seeded admin owns SUPER_ADMIN: every action atom of the vocabulary, "
                        + "not a hard-coded count");
        assertTrue(seededAdminAtoms.contains(OWN_AGENT_ATOM),
                "PLAN-0750 M1: SUPER_ADMIN carries the restored own-agent atom (parity mandate)");
        assertEquals(PermissionAtomCatalog.actionAtoms().size()
                        + SystemGrantPresetCatalog.mcpCeilingAtoms().size(), seededAdminRows.size(),
                "one materialized row per action atom plus the task-870 mcp:* ceiling; "
                        + "capability atoms are never rows");

        Session session = sessionService.create(userId, workspaceId, "Grant test Session", null, null);
        sessionId = session.getId().toString();

        Set<String> userAtoms = roleAtoms("user", user.getId());
        assertEquals(USER_DEFAULT_ATOMS, userAtoms,
                "the USER default is BASE_ATOMS (five allow classes plus the collaboration faces"
                        + " and both harness-history faces) plus MEMORY_WRITE_SELF/PLUGIN_INVOKE,"
                        + " the PLAN-0750 M1 own-agent atom and MANAGE_PERSONAL_SKILLS;"
                        + " credential atoms stay out");
        assertTrue(userAtoms.containsAll(USER_ALLOW_ATOMS),
                "the five allow classes are still materialized");
        assertEquals(USER_DEFAULT_ATOMS.size(), roleRows("user", user.getId()).size(),
                "one instance-tier row per USER atom (the size of USER_DEFAULT_ATOMS, computed from"
                        + " the same expectation set)");
        assertEquals(0, grantRepository.findBySubjectTypeAndSubjectId("agent", session.getId()).size(),
                "Session creation no longer materializes a Session-subject Agent default (PLAN-0374 T2.7)");
        assertEquals("read", roleRows("user", user.getId()).get(0).getReadState());

        roleRows("user", user.getId()).forEach(row -> grantIds.add(row.getId()));
        List<AuditLog> auditRows = auditRows(userId, MATERIALIZED_ACTION);
        int auditsBeforeSecondEnsure = auditRows.size();
        assertEquals(2, auditRows.size(),
                "one audit row per materialization *change*, not one per atom: the USER tier on "
                        + "registration and the workspace-owner binding written by the default "
                        + "workspace creation (PLAN-0610 W3-3); the Agent snapshot only appears via "
                        + "an explicit ensure (PLAN-0374 T2.7)");
        auditRows.forEach(row -> auditIds.add(row.getId()));

        grantDefaultService.ensureUserDefault(user);
        grantDefaultService.ensureAgentSessionDefault(session);
        AuthorizationGrant agentDefault = grantRepository.findBySubjectTypeAndSubjectId(
                        "agent", session.getId()).stream()
                .filter(grant -> GrantSources.AGENT_DEFAULT.equals(grant.getSource()))
                .findFirst()
                .orElseThrow();
        grantIds.add(agentDefault.getId());
        assertEquals("read", agentDefault.getReadState());
        assertEquals(USER_DEFAULT_ATOMS.size(), agentDefault.getPermissions().size(),
                "round-2 P1-1: the frozen Agent snapshot keeps the whole USER atom array in one row "
                        + "(the whole USER_DEFAULT_ATOMS set, not five)");
        assertEquals("instance", agentDefault.getScopeType());
        assertEquals(1L, grantRepository.countBySubjectTypeAndSubjectIdAndSource(
                "agent", session.getId(), GrantSources.AGENT_DEFAULT));
        assertEquals((long) USER_DEFAULT_ATOMS.size(), roleRows("user", user.getId()).size(),
                "one instance-tier row per USER atom (the WS_OWNER workspace rows are a different tier)");
        assertEquals(auditsBeforeSecondEnsure, auditRows(userId, MATERIALIZED_ACTION).size(),
                "a second ensureUserDefault with an unchanged set writes no further audit row");
        assertEquals(1, auditRows(userId, AGENT_DEFAULT_ACTION).size());
    }

    /** design #15: registration materializes the USER minimal set, scoped to the registrant's own resources. */
    @Test
    void registeredUserDefaultGrantIsMinimalAndEvaluatorScopesItToOwnWorkspaceOnly() {
        AuthResponse registered = register(
                new RegisterRequest("grant-minimal-" + UUID.randomUUID() + "@test.com",
                        "grant-test-password", "Minimal set test"));
        userId = registered.getUser().getId();
        workspaceId = registered.getWorkspaceId();

        Set<String> userAtoms = roleAtoms("user", UUID.fromString(userId));
        assertEquals(USER_DEFAULT_ATOMS, userAtoms,
                "the materialized USER set carries the five allow classes plus MEMORY_WRITE_SELF,"
                        + "/PLUGIN_INVOKE and the PLAN-0750 M1 own-agent atom");
        roleRows("user", UUID.fromString(userId)).forEach(row -> grantIds.add(row.getId()));

        // PLAN-0750 M1 (G1) scope contract: the atom resolves again, as an instance-bindable action
        // atom — NOT a capability, and not bindable in a workspace scope (the create produces no
        // binding, so a workspace-scoped grant of it would be meaningless).
        PermissionAtomCatalog.Atom ownAgent = PermissionAtomCatalog.atom(OWN_AGENT_ATOM);
        assertFalse(ownAgent.capability(), "the own-agent atom is an action atom, not a capability");
        assertTrue(ownAgent.instanceOnly(), "creating one's own principal is instance-bindable only");
        assertTrue(ownAgent.agentPrincipalForbidden(),
                "an agent principal is a grantee, never an account creator");
        for (String tierCreation : List.of(ToolFaceRegistry.ACTION_MANAGE_WORKSPACE_AGENTS,
                ToolFaceRegistry.ACTION_CREATE_ACCOUNT)) {
            assertFalse(userAtoms.contains(tierCreation),
                    "the USER default does not widen tier creation: " + tierCreation
                            + " still needs its own atom (WORKSPACE/INSTANCE-scope principals)");
        }

        for (String actionClass : USER_ALLOW_ATOMS) {
            assertTrue(grantAuthorizationService.allowsUserOnly(
                            request(actionClass, "notes/today.md")),
                    "the minimal set covers " + actionClass + " on the registrant's own workspace");
        }
        assertTrue(grantAuthorizationService.allowsUserOnly(request(OWN_AGENT_ATOM, "*")),
                "PLAN-0750 M1: the registrant may create its own user-level principal — the atom is"
                        + " part of the USER default set (it never widens the workspace or instance"
                        + " tier creation rights asserted above)");
        assertFalse(grantAuthorizationService.allowsUserOnly(
                        request("credential_use", "credential:" + UUID.randomUUID())),
                "credential is outside the minimal set (zero over-privilege, PLAN-0496 atoms)");

        User foreignOwner = userRepository.save(new User("foreign-" + UUID.randomUUID() + "@test.com",
                "hash", "Foreign owner"));
        Workspace foreignWorkspace = workspaceFixture.createOwnedWorkspace("Foreign",
                foreignOwner.getId().toString());
        foreignWorkspaceId = foreignWorkspace.getId();
        assertFalse(grantAuthorizationService.allowsUserOnly(new PolicyRequest(
                        "read_file", List.of("read"), List.of("src/main.java"), ToolShape.STRUCTURED,
                        userId, foreignWorkspace.getId().toString(), null, null, null)),
                "the materialized rows stay confined to workspaces where the registrant is a member");

        assertTrue(policyEngine.allowsByGrant(PolicyContext.EMPTY, "read_file",
                        "{\"params\":{\"arguments\":{\"path\":\"notes/today.md\"}}}",
                        null, userId, workspaceId, true),
                "a workspace-relative read inside the registrant's own workspace passes the gate");
        assertFalse(policyEngine.allowsByGrant(PolicyContext.EMPTY, "write_file",
                        "{\"params\":{\"arguments\":{\"path\":\"C:\\\\outside\\\\secret\"}}}",
                        null, userId, workspaceId, true),
                "the HardGuard L0 floor keeps the minimal set off absolute host paths");
    }

    @Test
    void attachmentUploadCreatesRootSessionWithoutAgentSnapshot() throws IOException {
        AuthResponse registered = register(new RegisterRequest(
                "grant-attachment-" + UUID.randomUUID() + "@test.com", "grant-test-password",
                "Attachment grant test"));
        userId = registered.getUser().getId();
        workspaceId = registered.getWorkspaceId();
        sessionId = UUID.randomUUID().toString();

        BatchUploadResult upload = chatAttachmentService.upload(sessionId,
                List.of(new MockMultipartFile("files", "attachment.txt", "text/plain",
                        "test content".getBytes(StandardCharsets.UTF_8))),
                userId, workspaceId);

        assertEquals(1, upload.getSuccess().size());
        Session session = sessionRepository.findById(UUID.fromString(sessionId)).orElseThrow();
        assertNull(session.getKind(), "attachment upload creates a root Session");
        assertEquals(0L, grantRepository.countBySubjectTypeAndSubjectIdAndSource(
                "agent", session.getId(), GrantSources.AGENT_DEFAULT),
                "attachment placeholder stays principal-null with no Agent snapshot (PLAN-0374 T2.7)");
        grantRepository.findAll().stream()
                .filter(grant -> ("user".equals(grant.getSubjectType())
                        && UUID.fromString(userId).equals(grant.getSubjectId())
                        || "agent".equals(grant.getSubjectType()) && session.getId().equals(grant.getSubjectId()))
                        && GrantSources.EVALUATION_SOURCES.contains(grant.getSource()))
                .map(AuthorizationGrant::getId)
                .forEach(grantIds::add);
        auditRows(userId, MATERIALIZED_ACTION).forEach(row -> auditIds.add(row.getId()));
    }

    @Test
    void importCommitsSuccessfulChatsAndRollsBackOnlyFailedChat() {
        AuthResponse registered = register(new RegisterRequest(
                "grant-import-" + UUID.randomUUID() + "@test.com", "grant-test-password", "Import grant test"));
        userId = registered.getUser().getId();
        workspaceId = registered.getWorkspaceId();
        UUID goodSessionId = UUID.randomUUID();
        UUID badSessionId = UUID.randomUUID();
        UUID laterSessionId = UUID.randomUUID();
        importedSessionIds.add(goodSessionId);
        importedSessionIds.add(badSessionId);
        importedSessionIds.add(laterSessionId);
        String json = """
                {"chats":[
                  {"id":"%s","title":"Good","createdAt":"2024-01-01T00:00:00Z","messages":[]},
                  {"id":"%s","title":"Bad","createdAt":"2024-01-01T00:00:00Z","messages":[
                    {"role":"user","content":"saved before later failure","createdAt":"2024-01-01T00:00:00Z"},
                    {"role":"unknown","content":"bad role","createdAt":"2024-01-01T00:00:00Z"}
                  ]},
                  {"id":"%s","title":"Later","createdAt":"2024-01-01T00:00:00Z","messages":[]}
                ]}
                """.formatted(goodSessionId, badSessionId, laterSessionId);

        ImportService.ImportResult result = importService.importChats(json, userId, workspaceId);

        assertEquals(2, result.getImported());
        assertEquals(0, result.getSkipped());
        assertNotNull(result.getLastError());
        assertEquals(goodSessionId, sessionRepository.findById(goodSessionId).orElseThrow().getId());
        assertFalse(sessionRepository.findById(badSessionId).isPresent(),
                "failed chat Session must roll back with its message insert");
        assertEquals(0, messageRepository.findBySessionIdOrderByCreatedAtAsc(badSessionId.toString()).size(),
                "messages saved before a later message failure must roll back");
        assertTrue(sessionRepository.findById(laterSessionId).isPresent(),
                "a failed chat must not prevent later chats from importing");
        for (UUID session : List.of(goodSessionId, badSessionId, laterSessionId)) {
            assertEquals(0L, grantRepository.countBySubjectTypeAndSubjectIdAndSource(
                    "agent", session, GrantSources.AGENT_DEFAULT),
                    "imported Sessions stay principal-null with no Agent snapshot (PLAN-0374 T2.7)");
        }
    }

    @Test
    void concurrentDefaultEnsureCreatesOneMaterializationAndOneAudit() throws Exception {
        AuthResponse registered = register(new RegisterRequest(
                "grant-concurrent-" + UUID.randomUUID() + "@test.com", "grant-test-password",
                "Concurrent grant test"));
        userId = registered.getUser().getId();
        workspaceId = registered.getWorkspaceId();
        Session session = new Session(workspaceId, userId, "Concurrent default grant Session");
        session.setId(UUID.randomUUID());
        session.setConfigSnapshot(new tools.jackson.databind.ObjectMapper().createObjectNode());
        session = sessionRepository.saveAndFlush(session);
        sessionId = session.getId().toString();
        User user = userRepository.findById(UUID.fromString(userId)).orElseThrow();
        grantRepository.deleteAll(grantRepository.findBySubjectTypeAndSubjectId("user", user.getId()));
        // The registration materialization already wrote one audit row; the concurrent block is
        // measured on its own delta.
        auditRows(userId, MATERIALIZED_ACTION).forEach(row -> auditLogRepository.deleteById(row.getId()));
        int materializationAuditsBefore = auditRows(userId, MATERIALIZED_ACTION).size();
        CountDownLatch start = new CountDownLatch(1);

        try (ExecutorService executor = Executors.newFixedThreadPool(4)) {
            Session target = session;
            var firstSessionEnsure = executor.submit(() -> {
                start.await();
                grantDefaultService.ensureAgentSessionDefault(target);
                return null;
            });
            var secondSessionEnsure = executor.submit(() -> {
                start.await();
                grantDefaultService.ensureAgentSessionDefault(target);
                return null;
            });
            var firstUserEnsure = executor.submit(() -> {
                start.await();
                grantDefaultService.ensureUserDefault(user);
                return null;
            });
            var secondUserEnsure = executor.submit(() -> {
                start.await();
                grantDefaultService.ensureUserDefault(user);
                return null;
            });
            start.countDown();
            firstSessionEnsure.get(10, TimeUnit.SECONDS);
            secondSessionEnsure.get(10, TimeUnit.SECONDS);
            firstUserEnsure.get(10, TimeUnit.SECONDS);
            secondUserEnsure.get(10, TimeUnit.SECONDS);
        }

        assertEquals(1L, grantRepository.countBySubjectTypeAndSubjectIdAndSource(
                "agent", session.getId(), GrantSources.AGENT_DEFAULT),
                "concurrent ensures keep exactly one frozen Agent snapshot");
        assertEquals((long) USER_DEFAULT_ATOMS.size(), roleRows("user", user.getId()).size(),
                "concurrent ensures keep exactly one instance-tier row per atom (uq_grants_role_atom); "
                        + "the count follows USER_DEFAULT_ATOMS so a new granted atom cannot slip past");
        assertTrue(roleAtoms("user", user.getId()).contains("action:MEMORY_WRITE_SELF"),
                "the last appended atom is the BL-345 SELF atom, not a duplicated base atom");
        // The grants were wiped above, so the first ensure re-creates the instance set (one audit
        // row); the concurrent second ensure changes nothing (no further row).
        assertEquals(materializationAuditsBefore + 1, auditRows(userId, MATERIALIZED_ACTION).size(),
                "the re-materialization audits once and the concurrent second ensure nothing");
        assertEquals(1, auditRows(userId, AGENT_DEFAULT_ACTION).size());
    }

    // ---------------------------------------------------------------- helpers

    /**
     * The subject's <b>instance-tier</b> materialized rows. PLAN-0610 W3-3 binds the workspace creator
     * to {@code WS_OWNER}, which materializes workspace-scope rows for the same subject; the default
     * set assertions are about the instance tier, so the workspace scope is filtered out here.
     */
    private List<AuthorizationGrant> roleRows(String subjectType, UUID subjectId) {
        return grantRepository.findBySubjectTypeAndSubjectIdAndSource(subjectType, subjectId,
                        // task-933 / R39: the materialized set moved `preset` -> `assigned`
                        // (V186 converted every persisted row; the CHECK retired `preset`).
                        GrantSources.ASSIGNED).stream()
                .filter(grant -> "instance".equals(grant.getScopeType()))
                .toList();
    }

    private Set<String> roleAtoms(String subjectType, UUID subjectId) {
        Set<String> atoms = new LinkedHashSet<>();
        for (AuthorizationGrant grant : roleRows(subjectType, subjectId)) {
            grant.getPermissions().forEach(atom -> atoms.add(atom.get("actionClass").asText()));
        }
        return atoms;
    }

    private List<AuditLog> auditRows(String actorUserId, String action) {
        return auditLogRepository.findByUserIdOrderByCreatedAtDesc(actorUserId).stream()
                .filter(row -> action.equals(row.getAction()))
                .toList();
    }

    private PolicyRequest request(String actionClass, String resource) {
        return new PolicyRequest("probe_tool", List.of(actionClass), List.of(resource),
                ToolShape.STRUCTURED, userId, workspaceId, null, null, null);
    }
}
