package com.cc01cc.p.xihe.cp.policy;

import com.cc01cc.p.xihe.cp.AbstractReusableIntegrationTest;
import com.cc01cc.p.xihe.cp.config.TenantContext;
import com.cc01cc.p.xihe.cp.policy.entity.GrantPreset;
import com.cc01cc.p.xihe.cp.policy.entity.GrantPresetBinding;
import com.cc01cc.p.xihe.cp.policy.entity.GrantPresetAtom;
import com.cc01cc.p.xihe.cp.principal.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.workspace.entity.Workspace;
import com.cc01cc.p.xihe.cp.integration.WorkspaceFixture;
import com.cc01cc.p.xihe.cp.policy.repository.GrantPresetBindingRepository;
import com.cc01cc.p.xihe.cp.policy.repository.GrantPresetAtomRepository;
import com.cc01cc.p.xihe.cp.policy.repository.GrantPresetRepository;
import com.cc01cc.p.xihe.cp.principal.repository.AgentPrincipalRepository;
import com.cc01cc.p.xihe.cp.chat.repository.ChatRunRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionRepository;
import com.cc01cc.p.xihe.cp.auth.repository.UserRepository;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceAgentRepository;
import com.cc01cc.p.xihe.cp.principal.service.AgentPrincipalService;
import com.cc01cc.p.xihe.cp.chat.service.SessionParticipantService;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * PLAN-0673 V4.2 (③) — one decision, three independent ceilings.
 *
 * <p>{@code GrantAuthorizationService.allows} intersects <b>every</b> principal on the path: the
 * agent principal's own grant rows, the workspace binding snapshot (the BL-287 {@code cap}) and each
 * Session's frozen {@code agent_permissions_snapshot} (including the spawn ancestors). The individual
 * pieces are covered elsewhere ({@code SetWorkspaceCapGateIntegrationTest} for the cap,
 * {@code AgentDelegatorGrantIntegrationTest} for snapshot freezing), but no single case showed that
 * each of the three can be the <b>deciding</b> denial while the other two still allow.</p>
 *
 * <p>Fixture atoms are chosen so the three layers disagree (real role bindings + real
 * {@code setWorkspaceCap}, not hand-written grant rows):</p>
 *
 * <pre>
 *   principal grants (instance role)  {read, write, spawn_agent}   (+ the AGENT_USER defaults)
 *   workspace cap (snapshot)          {read, write, spawn_agent}   — never `network`
 *   spawn-child session snapshot      {read, network, spawn_agent} — never `write`
 * </pre>
 *
 * <p>Then: {@code read} is allowed by all three; {@code write} is refused by the session layer;
 * {@code network} is refused by the workspace cap; and {@code spawn_agent} — carried by the cap and
 * the session but <b>revoked</b> from the principal — is refused by the principal layer. Each denial
 * is paired with an assertion that the other two layers still contain the atom, so no assertion is
 * vacuous.</p>
 */
class GrantIntersectionThreeWayTest extends AbstractReusableIntegrationTest {

    // task-835: persisted grant rows/snapshots carry canonical atoms; fixtures use the stored form.
    private static final String READ = com.cc01cc.p.xihe.cp.policy.AtomNames.action(
            ToolFaceRegistry.ACTION_READ);
    private static final String WRITE = com.cc01cc.p.xihe.cp.policy.AtomNames.action(
            ToolFaceRegistry.ACTION_WRITE);
    private static final String NETWORK = com.cc01cc.p.xihe.cp.policy.AtomNames.action(
            ToolFaceRegistry.ACTION_NETWORK);
    private static final String SPAWN_AGENT = com.cc01cc.p.xihe.cp.policy.AtomNames.action(
            ToolFaceRegistry.ACTION_SPAWN_AGENT);

    @Autowired private UserRepository userRepository;
    @Autowired private WorkspaceFixture workspaceFixture;
    @Autowired private GrantPresetRepository accessRoleRepository;
    @Autowired private GrantPresetAtomRepository permissionRepository;
    @Autowired private GrantPresetBindingRepository bindingRepository;
    @Autowired private AgentPrincipalRepository principalRepository;
    @Autowired private SessionRepository sessionRepository;
    @Autowired private ChatRunRepository chatRunRepository;
    @Autowired private WorkspaceAgentRepository workspaceAgentRepository;
    @Autowired private AgentPrincipalService agentPrincipalService;
    @Autowired private SessionParticipantService sessionParticipantService;
    @Autowired private GrantAuthorizationService grantAuthorizationService;
    @Autowired private PresetGrantMaterializer materializer;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private JdbcTemplate jdbcTemplate;

    private String userId;
    private UUID ownerId;
    private UUID workspaceId;
    private UUID principalId;

    @AfterEach
    void clearTenant() {
        TenantContext.clear();
    }

    @Test
    void theDecisionIsTheIntersectionOfPrincipalGrantWorkspaceCapAndSessionSnapshot() throws Exception {
        User owner = newUser("3way");
        ownerId = owner.getId();
        userId = owner.getId().toString();
        Workspace workspace = workspaceFixture.createOwnedWorkspace("Three-way ws", userId);
        workspaceId = workspace.getId();
        // Real authority, real path: the operator must hold what it hands out, so the fixture promotes
        // it to the instance super administrator (the delegation the product itself expects).
        bindInstanceSystemRole(owner.getId(), SystemGrantPresetCatalog.SUPER_ADMIN);

        AgentPrincipal principal = agentPrincipalService.createPrincipal(userId, "ThreeWayAgent",
                null, emptyTemplateSnapshot());
        principalId = principal.getId();

        // ① principal grant layer — a real instance-scope role binding, materialized.
        GrantPreset spawnRole = newRole("THREEWAY_SPAWN", List.of(SPAWN_AGENT));
        bindRole(spawnRole.getId(), "agent_principal", principalId, AccessScope.instance());

        // ② workspace cap layer — the real write path (BL-287): `network` is deliberately left out
        // even though the principal itself holds it through its default role.
        JsonNode cap = atoms(READ, WRITE, SPAWN_AGENT);
        agentPrincipalService.setWorkspaceCap(userId, workspaceId, principalId, cap);

        // ③ session snapshot layer — the frozen per-Session cap; the spawn child refuses `write`.
        ArrayNode rootCap = atoms(READ, WRITE, NETWORK, SPAWN_AGENT);
        ArrayNode childCap = atoms(READ, NETWORK, SPAWN_AGENT);
        Session root = saveSession(rootCap);
        ChatRun parentRun = saveRun(root);
        Session child = saveSpawnChild(root, parentRun, childCap);

        // The three layers really disagree (non-vacuity precondition).
        assertTrue(principalAtoms().contains(SPAWN_AGENT), "principal grant carries spawn_agent");
        assertTrue(capAtoms().contains(SPAWN_AGENT), "workspace cap carries spawn_agent");
        assertTrue(snapshot(child).contains(SPAWN_AGENT), "child session snapshot carries spawn_agent");
        assertFalse(capAtoms().contains(NETWORK), "workspace cap excludes network");
        assertFalse(snapshot(child).contains(WRITE), "child session snapshot excludes write");

        assertTrue(allows(child, READ), "all three layers allow read");
        assertFalse(allows(child, WRITE),
                "the session snapshot is the deciding denial for write (grant + cap allow it)");
        assertFalse(allows(child, NETWORK),
                "the workspace cap is the deciding denial for network (grant + session allow it)");

        // ④ principal layer: revoke the spawn_agent grant. The cap row and the session snapshots stay
        // untouched, so only the principal layer still refuses.
        bindingRepository.deleteAll(bindingRepository
                .findBySubjectTypeAndSubjectIdAndScopeType("agent_principal", principalId,
                        AccessScope.INSTANCE));
        bindingRepository.flush();
        materializer.materializeSubject("agent_principal", principalId, owner.getId(), null);
        assertFalse(principalAtoms().contains(SPAWN_AGENT), "the revocation removed the grant");
        assertTrue(capAtoms().contains(SPAWN_AGENT), "the cap snapshot still carries spawn_agent");
        assertTrue(snapshot(child).contains(SPAWN_AGENT), "the session snapshot is frozen with it");
        assertFalse(allows(child, SPAWN_AGENT),
                "the principal grant is the deciding denial once it is revoked");
        assertTrue(allows(child, READ), "read is still allowed — only the revoked atom is denied");
    }

    // ── decision helper ─────────────────────────────────────────────────────

    private boolean allows(Session session, String actionClass) {
        SessionParticipantService.Responder primary =
                sessionParticipantService.responderFor(session.getId(), null);
        return grantAuthorizationService.allows(new PolicyRequest("write_file",
                List.of(actionClass), List.of("src/main.java"), ToolShape.STRUCTURED,
                userId, workspaceId.toString(), session.getId().toString(),
                primary == null ? null : primary.principalId().toString(),
                primary == null ? null : primary.participantId().toString()));
    }

    // ── layer readers (the same tables the decision reads) ──────────────────

    private List<String> principalAtoms() {
        return jdbcTemplate.queryForList("SELECT a->>'actionClass' FROM grants g,"
                        + " jsonb_array_elements(g.permissions) a WHERE g.subject_type = 'agent_principal'"
                        + " AND g.subject_id = ? AND g.scope_type = 'instance'",
                String.class, principalId);
    }

    private List<String> capAtoms() {
        return jdbcTemplate.queryForList("SELECT a->>'actionClass' FROM workspace_agents w,"
                        + " jsonb_array_elements(w.permissions_snapshot) a"
                        + " WHERE w.principal_id = ? AND w.workspace_id = ?",
                String.class, principalId, workspaceId);
    }

    /**
     * task-1373: a Session no longer freezes a cap column. Its authorization level is its default-TO
     * participant's workspace binding cap — the same row {@code GrantAuthorizationService} intersects
     * for every hop of the path.
     */
    private List<String> snapshot(Session session) {
        return jdbcTemplate.queryForList(
                "SELECT (a::jsonb)->>'actionClass' FROM session_participants p,"
                        + " unnest(p.session_permission) a"
                        + " WHERE p.session_id = ? ORDER BY p.order_index LIMIT 1",
                String.class, session.getId());
    }

    // ── fixtures ────────────────────────────────────────────────────────────

    private User newUser(String prefix) {
        String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 8);
        return userRepository.saveAndFlush(new User(
                prefix + "-" + suffix + "@test.local", "hash", prefix, prefix + suffix));
    }

    private GrantPreset newRole(String prefix, List<String> atoms) {
        String name = prefix + "_" + UUID.randomUUID().toString().replace("-", "")
                .substring(0, 8).toUpperCase();
        GrantPreset role = accessRoleRepository.saveAndFlush(new GrantPreset(
                UUID.randomUUID(), name, name, null, false));
        for (String atom : atoms) {
            PermissionAtomCatalog.Atom ref = PermissionAtomCatalog.atom(atom);
            permissionRepository.saveAndFlush(
                    new GrantPresetAtom(role.getId(), ref.name(), ref.canonicalResource()));
        }
        return role;
    }

    private void bindRole(UUID roleId, String subjectType, UUID subjectId, AccessScope scope) {
        bindingRepository.saveAndFlush(new GrantPresetBinding(roleId, subjectType, subjectId,
                scope.type(), scope.id(), ownerId));
        materializer.materializeSubject(subjectType, subjectId, ownerId, null);
    }

    private void bindInstanceSystemRole(UUID subjectId, String roleName) {
        UUID roleId = accessRoleRepository.findByName(roleName).orElseThrow().getId();
        bindRole(roleId, "user", subjectId, AccessScope.instance());
    }

    private Session saveSession(ArrayNode permissionsSnapshot) {
        Session session = new Session(workspaceId.toString(), userId, "Three-way root agent");
        session.setId(UUID.randomUUID());
        Session saved = sessionRepository.saveAndFlush(session);
        bindPrimaryParticipant(saved.getId().toString(), principalId.toString());
        return saved;
    }

    private ChatRun saveRun(Session session) {
        ChatRun run = new ChatRun(UUID.randomUUID().toString(), session.getId().toString(), userId,
                workspaceId.toString(), "three-way-run", "three-way-hash", "provider", "model",
                "workspace", "running");
        return chatRunRepository.saveAndFlush(run);
    }

    private Session saveSpawnChild(Session parent, ChatRun parentRun, ArrayNode permissionsSnapshot) {
        Session child = new Session(workspaceId.toString(), userId, "Three-way spawn agent");
        child.setId(UUID.randomUUID());
        child.setSpawnedFromSessionId(parent.getId());
        child.setSpawnedFromRunId(parentRun.getId());
        child.setSpawnedAt(Instant.now());
        child.setKind(Session.KIND_SPAWN);
        Session saved = sessionRepository.saveAndFlush(child);
        bindPrimaryParticipant(saved.getId().toString(), principalId.toString());
        SessionParticipantService.Responder primary =
                sessionParticipantService.responderFor(saved.getId(), null);
        sessionParticipantService.update(userId, workspaceId.toString(), saved.getId().toString(),
                primary.participantId().toString(),
                new SessionParticipantService.UpdateRequest(null, null, null, null, null, null,
                        true, List.of(
                        new SessionParticipantService.PermissionAtomInput(READ, "*"),
                        new SessionParticipantService.PermissionAtomInput(SPAWN_AGENT, "*"))));
        return saved;
    }

    private ArrayNode atoms(String... actionClasses) {
        ArrayNode permissions = objectMapper.createArrayNode();
        for (String actionClass : actionClasses) {
            ObjectNode atom = objectMapper.createObjectNode();
            atom.put("actionClass", actionClass);
            atom.put("resource", "*");
            permissions.add(atom);
        }
        return permissions;
    }

    /** The creation snapshot the service accepts: an object whose {@code permissions} is an array. */
    private ObjectNode emptyTemplateSnapshot() {
        ObjectNode snapshot = objectMapper.createObjectNode();
        snapshot.set("permissions", objectMapper.createArrayNode());
        return snapshot;
    }
}
