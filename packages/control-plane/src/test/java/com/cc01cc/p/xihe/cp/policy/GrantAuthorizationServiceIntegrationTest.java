package com.cc01cc.p.xihe.cp.policy;

import com.cc01cc.p.xihe.cp.support.TestAgentPrincipals;
import com.cc01cc.p.xihe.cp.integration.TestDataFactory;
import com.cc01cc.p.xihe.cp.integration.WorkspaceFixture;

import com.cc01cc.p.xihe.cp.AbstractReusableIntegrationTest;
import com.cc01cc.p.xihe.cp.auth.AgentRunTokenAuthentication;
import com.cc01cc.p.xihe.cp.auth.AgentRunTokenService;
import com.cc01cc.p.xihe.cp.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.entity.AuthorizationGrant;
import com.cc01cc.p.xihe.cp.entity.ChatRun;
import com.cc01cc.p.xihe.cp.entity.ConfigEntity;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.entity.GrantPreset;
import com.cc01cc.p.xihe.cp.entity.GrantPresetBinding;
import com.cc01cc.p.xihe.cp.entity.Session;
import com.cc01cc.p.xihe.cp.entity.User;
import com.cc01cc.p.xihe.cp.entity.WorkspaceAgent;
import com.cc01cc.p.xihe.cp.entity.WorkspaceAgentId;
import com.cc01cc.p.xihe.cp.entity.Workspace;
import com.cc01cc.p.xihe.cp.entity.WorkspaceRole;
import com.cc01cc.p.xihe.cp.repository.AgentPrincipalRepository;
import com.cc01cc.p.xihe.cp.repository.AuthorizationGrantRepository;
import com.cc01cc.p.xihe.cp.repository.ChatRunRepository;
import com.cc01cc.p.xihe.cp.repository.ConfigJpaRepository;
import com.cc01cc.p.xihe.cp.repository.SessionRepository;
import com.cc01cc.p.xihe.cp.repository.WorkspaceAgentRepository;
import com.cc01cc.p.xihe.cp.repository.UserRepository;
import com.cc01cc.p.xihe.cp.repository.WorkspaceRepository;
import com.cc01cc.p.xihe.cp.service.AgentPrincipalService;
import com.cc01cc.p.xihe.cp.service.AgentTemplateService;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.context.SecurityContextHolder;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GrantAuthorizationServiceIntegrationTest extends AbstractReusableIntegrationTest {

    @Autowired
    private GrantAuthorizationService grantAuthorizationService;

    /** B 类夹具单一来源（BL-326）：生产注册路径就是 ensureUserDefault。 */
    @Autowired
    private GrantDefaultService grantDefaultService;

    @Autowired
    private PolicyEngine policyEngine;

    @Autowired
    private AgentPrincipalRepository agentPrincipalRepository;

    @Autowired
    private AuthorizationGrantRepository grantRepository;

    @Autowired
    private WorkspaceAgentRepository workspaceAgentRepository;

    @Autowired
    private ChatRunRepository chatRunRepository;

    @Autowired
    private SessionRepository sessionRepository;

    @Autowired
    private WorkspaceRepository workspaceRepository;

    @Autowired
    private WorkspaceFixture workspaceFixture;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private AgentPrincipalService agentPrincipalService;

    @Autowired
    private AgentTemplateService agentTemplateService;

    @Autowired
    private ConfigJpaRepository configJpaRepository;

    @Autowired
    private com.cc01cc.p.xihe.cp.repository.GrantPresetRepository accessRoleRepository;

    @Autowired
    private com.cc01cc.p.xihe.cp.repository.GrantPresetBindingRepository bindingRepository;

    @Autowired
    private PresetGrantMaterializer materializer;

    @Autowired
    private AuthzContext authzContext;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private AgentRunTokenService agentRunTokens;

    private String userId;
    /** task-81 / G-2：共用前置里的读会话 id（{@link #seedPrefixFixture()} 填）。 */
    private String prefixSessionId;
    private UUID workspaceId;
    private UUID unjoinedWorkspaceId;
    private UUID principalId;
    private UUID actingOwnerBId;
    private UUID parentRunId;
    private final List<UUID> sessionIds = new ArrayList<>();
    private final List<UUID> chatRunIds = new ArrayList<>();
    private final List<UUID> grantIds = new ArrayList<>();
    private final List<WorkspaceAgentId> workspaceAgentIds = new ArrayList<>();
    private final List<UUID> configIds = new ArrayList<>();
    /** Seeded config rows this fixture merged into: id -> the document to put back in {@code @AfterEach}. */
    private final java.util.Map<UUID, String> mergedConfigOriginals = new java.util.LinkedHashMap<>();

    @AfterEach
    void cleanFixtures() {
        SecurityContextHolder.clearContext();
        // PLAN-0625: the instance agent-config rows are product seeds (V97/V98). The fixture appends
        // to them, so the shared rows are restored byte-identical before the fixture's own rows go.
        mergedConfigOriginals.forEach((id, originalValue) -> configJpaRepository.findById(id).ifPresent(row -> {
            row.setConfigValue(originalValue);
            configJpaRepository.saveAndFlush(row);
        }));
        mergedConfigOriginals.clear();
        configJpaRepository.deleteAllById(configIds);
        grantRepository.deleteAllById(grantIds);
        if (parentRunId != null) {
            jdbcTemplate.update("DELETE FROM agent_run_tokens WHERE run_id = ?", parentRunId);
            chatRunRepository.deleteById(parentRunId);
        }
        chatRunIds.forEach(runId -> {
            jdbcTemplate.update("DELETE FROM agent_run_tokens WHERE run_id = ?", runId);
            chatRunRepository.deleteById(runId);
        });
        sessionIds.forEach(sessionRepository::deleteById);
        workspaceAgentRepository.deleteAllById(workspaceAgentIds);
        if (principalId != null) {
            grantRepository.deleteAll(grantRepository.findBySubjectTypeAndSubjectId(
                    GrantPrincipalPathResolver.AGENT_PRINCIPAL, principalId));
            agentPrincipalRepository.deleteById(principalId);
        }
        if (unjoinedWorkspaceId != null) {
            workspaceRepository.deleteById(unjoinedWorkspaceId);
        }
        if (workspaceId != null) {
            workspaceFixture.unbindWorkspace(workspaceId);
            workspaceRepository.deleteById(workspaceId);
        }
        if (userId != null) {
            userRepository.deleteById(UUID.fromString(userId));
        }
        if (actingOwnerBId != null) {
            grantRepository.deleteAll(grantRepository.findBySubjectTypeAndSubjectId(
                    "user", actingOwnerBId));
            userRepository.deleteById(actingOwnerBId);
        }
    }

    @Test
    void actingUserGrantsNarrowAgentPermissionsForTheVerifiedSessionOwner() {
        User ownerA = userRepository.saveAndFlush(new User(
                "acting-a-" + UUID.randomUUID() + "@test.local", "hash", "Acting A"));
        userId = ownerA.getId().toString();
        Workspace workspace = workspaceFixture.createOwnedWorkspace(
                "Acting-user grant workspace", userId);
        workspaceId = workspace.getId();
        workspaceFixture.bindWorkspaceRole(workspaceId.toString(), userId, WorkspaceRole.OWNER);

        User ownerB = userRepository.saveAndFlush(new User(
                "acting-b-" + UUID.randomUUID() + "@test.local", "hash", "Acting B"));
        actingOwnerBId = ownerB.getId();
        workspaceFixture.bindWorkspaceRole(workspaceId.toString(), actingOwnerBId.toString(),
                WorkspaceRole.VIEWER);
        grantRepository.deleteAll(grantRepository.findBySubjectTypeAndSubjectId("user", ownerA.getId()));
        grantRepository.deleteAll(grantRepository.findBySubjectTypeAndSubjectId("user", ownerB.getId()));
        addGrant("user", ownerA.getId(), GrantSources.ASSIGNED, null, null, atoms("write"));
        addGrant("user", ownerB.getId(), GrantSources.ASSIGNED, null, null, atoms("read"));

        AgentPrincipal principal = TestAgentPrincipals.newUserAgentPrincipal(ownerA.getId());
        principal.setName("Acting-user Agent");
        principal.setCreatedByUserId(userId);
        principal.setDataPartition(AgentPrincipal.DATA_PARTITION_ACTING_USER);
        principal.setTemplateSnapshot(objectMapper.createObjectNode());
        principalId = agentPrincipalRepository.saveAndFlush(principal).getId();
        bindPrincipal(workspaceId, atoms("write"));
        addGrant(GrantPrincipalPathResolver.AGENT_PRINCIPAL, principalId,
                GrantSources.ASSIGNED, null, null, atoms("write"));

        Session sessionA = saveAgentSession(workspaceId, userId, "Acting A", atoms("write"));
        Session sessionB = saveAgentSession(workspaceId, actingOwnerBId.toString(),
                "Acting B", atoms("write"));
        sessionParticipantService.ensureOwnerParticipant(sessionA.getId(), userId);
        sessionParticipantService.ensureOwnerParticipant(sessionB.getId(), actingOwnerBId.toString());
        ChatRun runA = saveActingRun(sessionA, ownerA.getId());
        ChatRun runB = saveActingRun(sessionB, actingOwnerBId);
        AgentRunTokenService.IssuedToken tokenA = agentRunTokens.issue(
                runA.getId(), sessionA.getId(), workspaceId, principalId,
                AgentRunTokenService.ISSUER_DISPATCH);
        AgentRunTokenService.IssuedToken tokenB = agentRunTokens.issue(
                runB.getId(), sessionB.getId(), workspaceId, principalId,
                AgentRunTokenService.ISSUER_DISPATCH);

        SecurityContextHolder.getContext().setAuthentication(
                AgentRunTokenAuthentication.of(tokenA.context()));
        assertTrue(grantAuthorizationService.allows(
                request(workspaceId, userId, sessionA, "write", "src/main.java"),
                runA.getId().toString()),
                "the Agent's grants intersect with owner A's write grant");

        SecurityContextHolder.getContext().setAuthentication(
                AgentRunTokenAuthentication.of(tokenB.context()));
        assertFalse(grantAuthorizationService.allows(
                request(workspaceId, actingOwnerBId.toString(), sessionB, "write", "src/main.java"),
                runB.getId().toString()),
                "owner A's write grant must not be reused for owner B's run");
        assertFalse(grantAuthorizationService.allows(
                request(workspaceId, actingOwnerBId.toString(), sessionB, "write", "src/main.java"),
                runA.getId().toString()),
                "a request carrying run B's owner and Session cannot claim run A");

        SecurityContextHolder.getContext().setAuthentication(
                AgentRunTokenAuthentication.of(tokenA.context()));
        assertFalse(grantAuthorizationService.allows(
                request(workspaceId, actingOwnerBId.toString(), sessionB, "write", "src/main.java"),
                runB.getId().toString()),
                "run A's verified token cannot authorize a request carrying owner B and Session B");
    }

    @Test
    void stablePrincipalCapsAndWorkspaceBindingControlAgentActions() throws Exception {
        User user = userRepository.save(new User("grant-path-" + UUID.randomUUID() + "@test.com",
                "hash", "Grant path test"));
        userId = user.getId().toString();
        Workspace workspace = workspaceFixture.createOwnedWorkspace("Grant path test", userId);
        workspaceId = workspace.getId();
        workspaceFixture.bindWorkspaceRole(workspaceId.toString(), userId, WorkspaceRole.OWNER);

        AgentPrincipal principal = TestAgentPrincipals.newUserAgentPrincipal(UUID.fromString(userId));
        principal.setName("Grant path test agent");
        principal.setCreatedByUserId(userId);
        principal.setTemplateSnapshot(objectMapper.createObjectNode());
        principalId = agentPrincipalRepository.saveAndFlush(principal).getId();
        bindPrincipal(workspaceId, atoms("read"));

        Session rootSession = saveAgentSession(workspaceId, userId, "Root agent", atoms("read", "write"));
        Session unboundSession = new Session(workspaceId.toString(), userId, "Unbound agent session");
        unboundSession.setId(UUID.randomUUID());
        ObjectNode unboundSnapshot = objectMapper.createObjectNode();
        unboundSnapshot.putObject("values");
        unboundSession.setConfigSnapshot(unboundSnapshot);
        sessionRepository.saveAndFlush(unboundSession);
        sessionIds.add(unboundSession.getId());
        assertFalse(grantAuthorizationService.allows(request(workspaceId, userId,
                        unboundSession, "read", "src/main.java")),
                "principal-null Sessions cannot enter the Agent authorization path");

        String writeBody = "{\"params\":{\"arguments\":{\"path\":\"src/main.java\"}}}";
        parentRunId = UUID.randomUUID();
        ChatRun parentRun = chatRunRepository.saveAndFlush(new ChatRun(
                parentRunId.toString(), rootSession.getId().toString(), userId, workspaceId.toString(),
                "root-run", "root-hash", "provider", "model", "workspace", "running"));

        addGrant("user", UUID.fromString(userId), "assigned", null, null, atoms("read", "write"));
        UUID agentDefaultGrantId = addGrant(GrantPrincipalPathResolver.AGENT_PRINCIPAL,
                principalId, "assigned", null, null, atoms("read", "write"));
        assertTrue(policyEngine.allowsByGrant(PolicyContext.EMPTY, "write_file", writeBody,
                rootSession.getId().toString(), userId, workspaceId.toString(), true),
                "a member's own user grant permits a user-direct mutation");
        assertFalse(grantAuthorizationService.allows(request(workspaceId, userId, rootSession,
                        "write", "src/main.java")),
                "the Workspace binding cap constrains the stable principal grant set");
        assertFalse(policyEngine.allowsByGrant(PolicyContext.EMPTY, "write_file", writeBody,
                rootSession.getId().toString(), userId, workspaceId.toString(), false),
                "Agent actions use the stable principal and its live Workspace binding cap");
        assertFalse(policyEngine.allowsByGrant(PolicyContext.EMPTY, "write_file",
                "{\"params\":{\"arguments\":{\"path\":\"C:\\\\outside\\\\secret\"}}}",
                rootSession.getId().toString(), userId, workspaceId.toString(), true),
                "a wildcard grant cannot authorize an absolute host path");
        assertTrue(policyEngine.allowsByGrant(PolicyContext.EMPTY, "apply_patch",
                "{\"params\":{\"arguments\":{\"patches\":[{\"path\":\"src/main.java\"}]}}}",
                rootSession.getId().toString(), userId, workspaceId.toString(), true),
                "structured patch paths are extracted and scoped to the workspace");
        assertFalse(policyEngine.allowsByGrant(PolicyContext.EMPTY, "apply_patch",
                "{\"params\":{\"arguments\":{\"patches\":[{\"path\":\"../outside.java\"}]}}}",
                rootSession.getId().toString(), userId, workspaceId.toString(), true),
                "structured patch paths cannot escape the workspace");

        setBindingCap(workspaceId, atoms("read", "write"));
        assertTrue(grantAuthorizationService.allows(request(workspaceId, userId, rootSession,
                        "write", "src/main.java")),
                "principal grant, Workspace binding cap, and Session cap jointly permit the action");
        setBindingCap(workspaceId, atoms("read"));
        assertFalse(grantAuthorizationService.allows(request(workspaceId, userId, rootSession,
                        "write", "src/main.java")),
                "task-1373: a live Workspace binding cap narrows the next evaluation");
        AgentPrincipal activePrincipal = agentPrincipalRepository.findById(principalId).orElseThrow();
        activePrincipal.setDisabledAt(Instant.now());
        agentPrincipalRepository.saveAndFlush(activePrincipal);
        assertFalse(grantAuthorizationService.allows(request(workspaceId, userId, rootSession,
                        "write", "src/main.java")),
                "disabled principals cannot authorize new actions");
        activePrincipal.setDisabledAt(null);
        agentPrincipalRepository.saveAndFlush(activePrincipal);
        grantRepository.deleteById(agentDefaultGrantId);
        grantIds.remove(agentDefaultGrantId);
        assertTrue(grantAuthorizationService.allowsUserOnly(request(workspaceId, userId, rootSession,
                        "write", "src/main.java")),
                "User grants remain available to user-only operations");
        assertFalse(grantAuthorizationService.allows(request(workspaceId, userId, rootSession,
                        "write", "src/main.java")),
                "User grants cannot authorize an Agent when its stable principal has no grant");
        addGrant(GrantPrincipalPathResolver.AGENT_PRINCIPAL,
                principalId, "assigned", null, null, atoms("read", "write"));
        setBindingCap(workspaceId, atomWithResource("write", "src/*"));
        assertTrue(grantAuthorizationService.allows(request(workspaceId, userId,
                        rootSession, "write", "src/main.java")));
        assertFalse(grantAuthorizationService.allows(request(workspaceId, userId,
                        rootSession, "write", "docs/private.txt")),
                "Workspace cap resource patterns constrain concrete tool targets");
        setBindingCap(workspaceId, atoms("read", "write"));

        Workspace unjoinedWorkspace = workspaceRepository.save(
                TestDataFactory.directAttachWorkspace("Unjoined grant path test"));
        unjoinedWorkspaceId = unjoinedWorkspace.getId();
        Session unboundWorkspaceSession = saveAgentSession(unjoinedWorkspaceId, userId,
                "Unbound workspace agent", atoms("read", "write"));
        assertFalse(grantAuthorizationService.allows(request(unjoinedWorkspaceId, userId,
                        unboundWorkspaceSession, "write", "src/main.java")),
                "a stable principal without a Workspace binding cannot act there");
        bindPrincipal(unjoinedWorkspaceId, atoms("read"));
        assertFalse(grantAuthorizationService.allows(request(unjoinedWorkspaceId, userId,
                        unboundWorkspaceSession, "write", "src/main.java")),
                "the binding cap independently narrows principal-wide grants");
        assertTrue(grantAuthorizationService.allows(request(unjoinedWorkspaceId, userId,
                        unboundWorkspaceSession, "read", "src/main.java")));
        setBindingCap(unjoinedWorkspaceId, atoms("read", "write"));
        assertTrue(grantAuthorizationService.allows(request(unjoinedWorkspaceId, userId,
                        unboundWorkspaceSession, "write", "src/main.java")),
                "Agent Workspace binding is authoritative independently of human workspace membership");
        setBindingCap(workspaceId, atoms("read"));
        assertFalse(grantAuthorizationService.allows(request(workspaceId, userId,
                        rootSession, "write", "src/main.java")),
                "updating Workspace B cannot broaden Workspace A's binding cap");
        assertTrue(grantAuthorizationService.allows(request(unjoinedWorkspaceId, userId,
                        unboundWorkspaceSession, "write", "src/main.java")),
                "narrowing Workspace A's cap must not narrow Workspace B's independent cap");
        assertFalse(grantAuthorizationService.allowsUserOnly(new PolicyRequest(
                "write_file", List.of("write"), List.of("src/main.java"), ToolShape.STRUCTURED,
                userId, unjoinedWorkspaceId.toString(), null, null, null)),
                "wildcard grants cannot cross into a workspace where the user has no membership");
        workspaceAgentRepository.deleteById(new WorkspaceAgentId(principalId, unjoinedWorkspaceId));
        workspaceAgentIds.remove(new WorkspaceAgentId(principalId, unjoinedWorkspaceId));
        assertFalse(grantAuthorizationService.allows(request(unjoinedWorkspaceId, userId,
                        unboundWorkspaceSession, "write", "src/main.java")),
                "removing Workspace binding denies the next Agent action");

        UUID malformedGrantId = addGrant("user", UUID.fromString(userId), "assigned",
                "admin", UUID.randomUUID(), atoms("unknown-action"));
        assertFalse(policyEngine.allowsByGrant(PolicyContext.EMPTY, "write_file", writeBody,
                rootSession.getId().toString(), userId, workspaceId.toString(), true),
                "a malformed or out-of-vocabulary grant fails closed");
        grantRepository.deleteById(malformedGrantId);

        setBindingCap(workspaceId, atoms("read"));
        Session spawnSession = saveDerivedSession(workspaceId, userId, rootSession, parentRun,
                Session.KIND_SPAWN, atoms("write"));
        PolicyRequest spawnWrite = request(workspaceId, userId, spawnSession, "write", "src/main.java");

        boolean inFlightDecision = grantAuthorizationService.allows(spawnWrite);
        assertFalse(inFlightDecision, "the live ancestor binding cap constrains its spawned child");
        setBindingCap(workspaceId, atoms("read", "write"));

        Session forkSession = saveDerivedSession(workspaceId, userId, rootSession, parentRun,
                Session.KIND_FORK, atoms("write"));
        assertTrue(grantAuthorizationService.allows(
                request(workspaceId, userId, forkSession, "write", "src/main.java")),
                "a fork points to its source but does not inherit the source agent grant path");

        assertFalse(inFlightDecision, "a committed capability change does not revise an already returned decision");
        assertTrue(grantAuthorizationService.allows(spawnWrite),
                "the next tool-boundary evaluation must re-read the live ancestor binding cap");

        rootSession.setKind(Session.KIND_SPAWN);
        rootSession.setSpawnedFromSessionId(rootSession.getId());
        rootSession.setSpawnedFromRunId(parentRun.getId());
        rootSession.setSpawnedAt(Instant.now());
        sessionRepository.saveAndFlush(rootSession);
        assertFalse(grantAuthorizationService.allows(
                request(workspaceId, userId, rootSession, "write", "src/main.java")),
                "cyclic or inconsistent principal paths fail closed");
    }

    @Test
    void spawnAncestorChainsAndWorkspaceMembershipStayIndependentPerSubject() {
        User user = userRepository.save(new User("grant-chain-" + UUID.randomUUID() + "@test.com",
                "hash", "Grant chain test"));
        userId = user.getId().toString();
        Workspace workspace = workspaceFixture.createOwnedWorkspace("Grant chain test", userId);
        workspaceId = workspace.getId();
        workspaceFixture.bindWorkspaceRole(workspaceId.toString(), userId, WorkspaceRole.OWNER);

        AgentPrincipal principal = TestAgentPrincipals.newUserAgentPrincipal(UUID.fromString(userId));
        principal.setName("Grant chain agent");
        principal.setCreatedByUserId(userId);
        principal.setTemplateSnapshot(objectMapper.createObjectNode());
        principalId = agentPrincipalRepository.saveAndFlush(principal).getId();
        addGrant(GrantPrincipalPathResolver.AGENT_PRINCIPAL, principalId, "assigned", null, null,
                atoms("read", "write"));
        addGrant("user", UUID.fromString(userId), "assigned", null, null, atoms("read", "write"));
        bindPrincipal(workspaceId, atoms("read", "write"));

        Session memberSession = saveAgentSession(workspaceId, userId, "Member agent", atoms("read", "write"));
        PolicyRequest agentWrite = request(workspaceId, userId, memberSession, "write", "src/main.java");
        assertTrue(grantAuthorizationService.allows(agentWrite));

        workspaceFixture.unbindWorkspaceRole(workspaceId, UUID.fromString(userId));
        assertTrue(grantAuthorizationService.allows(agentWrite),
                "Agent actions follow the WorkspaceAgent binding, not human WorkspaceUser membership");
        assertFalse(grantAuthorizationService.allowsUserOnly(agentWrite),
                "revoking human membership denies the user-only path immediately");
        workspaceFixture.bindWorkspaceRole(workspaceId.toString(), userId, WorkspaceRole.OWNER);

        WorkspaceAgentId bindingId = new WorkspaceAgentId(principalId, workspaceId);
        workspaceAgentRepository.deleteById(bindingId);
        workspaceAgentIds.remove(bindingId);
        assertFalse(grantAuthorizationService.allows(agentWrite),
                "a Workspace member without a WorkspaceAgent binding cannot act as the Agent");
        assertTrue(grantAuthorizationService.allowsUserOnly(agentWrite),
                "human membership keeps the user-only path independent of the Agent binding");
        bindPrincipal(workspaceId, atoms("read", "write"));

        parentRunId = UUID.randomUUID();
        ChatRun parentRun = chatRunRepository.saveAndFlush(new ChatRun(
                parentRunId.toString(), memberSession.getId().toString(), userId, workspaceId.toString(),
                "chain-run", "chain-hash", "provider", "model", "workspace", "running"));
        Session spawnChild = saveDerivedSession(workspaceId, userId, memberSession, parentRun,
                Session.KIND_SPAWN, atoms("write"));
        UUID spawnRunId = UUID.randomUUID();
        ChatRun spawnRun = chatRunRepository.saveAndFlush(new ChatRun(
                spawnRunId.toString(), spawnChild.getId().toString(), userId, workspaceId.toString(),
                "spawn-run", "spawn-hash", "provider", "model", "workspace", "running"));
        chatRunIds.add(spawnRunId);
        Session grandChild = saveDerivedSession(workspaceId, userId, spawnChild, spawnRun,
                Session.KIND_SPAWN, atoms("read", "write"));

        assertTrue(grantAuthorizationService.allows(
                        request(workspaceId, userId, grandChild, "write", "src/main.java")),
                "every ancestor Session cap permits the action through the full spawn chain");
        setBindingCap(workspaceId, atoms("write"));
        assertFalse(grantAuthorizationService.allows(
                        request(workspaceId, userId, grandChild, "read", "src/main.java")),
                "task-1373: a narrowed ancestor binding cap denies an action the root would allow");

        setBindingCap(workspaceId, atoms("read"));
        assertFalse(grantAuthorizationService.allows(
                        request(workspaceId, userId, grandChild, "write", "src/main.java")),
                "a live ancestor binding cap re-denies the next tool-boundary evaluation");
    }

    @Test
    void principalLifecycleAndWorkspaceCapsAreAuditedWithoutChangingGlobalGrants() {
        User user = userRepository.saveAndFlush(new User("principal-lifecycle-" + UUID.randomUUID() + "@test.com",
                "hash", "Principal lifecycle test"));
        userId = user.getId().toString();
        // B 类根因（BL-326）：该账号随后 createPrincipal，默认 AGENT_USER 原子必须由调用者自身持有；
        // 走生产同一路径 ensureUserDefault，不手写原子名。
        grantDefaultService.ensureUserDefault(user);
        Workspace workspace = workspaceFixture.createOwnedWorkspace("Principal lifecycle", userId);
        workspaceId = workspace.getId();
        workspaceFixture.bindWorkspaceRole(workspaceId.toString(), userId, WorkspaceRole.OWNER);
        // read@*/write@* 已由 ensureUserDefault 的 USER 角色物化（uq_grants_role_atom 唯一约束），无需再手插。
        addGrant("user", UUID.fromString(userId), "assigned", null, null,
                atoms("MANAGE_WORKSPACE_AGENTS"));
        // BL-326/D22：`requireDisableAuthority` 只认 owner 或 MANAGE_AGENT_PRINCIPALS；0651 tier 移除后
        // workspace 作用域 principal 的 ownerUserId 为 null，所以"授权路径可用"必须由这个原子证明。
        addGrant("user", UUID.fromString(userId), "assigned", null, null,
                atoms("MANAGE_AGENT_PRINCIPALS"));

        ObjectNode snapshot = objectMapper.createObjectNode();
        snapshot.put("templateId", "template-code");
        snapshot.put("templateName", "Code");
        snapshot.put("roleName", "USER");
        snapshot.put("systemPrompt", "internal template prompt");
        snapshot.set("permissions", atoms("read", "write", "network"));
        AgentPrincipal principal = agentPrincipalService.createPrincipal(
                userId, "ScopedAgent", "template-code", snapshot);
        principalId = principal.getId();

        // 2026-11-04 裁定（PLAN-0629「role 行是唯一权威源」）：creation 不再写 template 快照行
        // （createAgentPrincipalGrant 已删除），权限只来自绑定角色 —— 原断言"creation intersects
        // template capabilities with creator grants"已过时。新规则：每个原子一行，集合 = 绑定角色原子集。
        // B 类（BL-326，2026-11-05）：V127/D-174 之后 agent principal 的默认 instance 角色是
        // **AGENT_USER**（BL-312 移除 CREATE_OWN_AGENT 后，其种子即基础集），不再是 USER。
        // 期望集合从角色目录单一来源派生，不写字面量。
        java.util.Set<String> expectedPresetAtoms =
                PresetAtomExpectations.declaredAtoms(SystemGrantPresetCatalog.AGENT_USER);
        java.util.Set<String> grantedAtoms = new java.util.LinkedHashSet<>();
        grantRepository.findBySubjectTypeAndSubjectId(
                        GrantPrincipalPathResolver.AGENT_PRINCIPAL, principalId).stream()
                .filter(grant -> GrantSources.ASSIGNED.equals(grant.getSource()))
                .forEach(grant -> grant.getPermissions()
                        .forEach(atom -> grantedAtoms.add(atom.path("actionClass").asText())));
        assertEquals(expectedPresetAtoms, grantedAtoms,
                "authority comes from the bound default role (one atom per row); the template "
                        + "snapshot write is gone");
        assertEquals(1, jdbcTemplate.queryForObject("SELECT count(*) FROM audit_logs "
                + "WHERE action = 'agent_principal_created' AND user_id = ? AND resource_id = ?",
                Integer.class, UUID.fromString(userId), principalId.toString()));
        String createAuditDetail = jdbcTemplate.queryForObject("SELECT details FROM audit_logs "
                + "WHERE action = 'agent_principal_created' AND user_id = ? AND resource_id = ?",
                String.class, UUID.fromString(userId), principalId.toString());
        assertFalse(createAuditDetail.contains("internal template prompt"),
                "principal audit records permission facts, not template prompt contents");
        assertFalse(workspaceAgentRepository.existsById(new WorkspaceAgentId(principalId, workspaceId)),
                "creating a principal must not implicitly bind it to a Workspace");

        WorkspaceAgent binding = agentPrincipalService.setWorkspaceCap(
                userId, workspaceId, principalId, atoms("read"));
        workspaceAgentIds.add(binding.getId());
        Session session = saveAgentSession(workspaceId, userId, "Bound agent", atoms("read", "write"));
        assertFalse(grantAuthorizationService.allows(request(workspaceId, userId,
                        session, "write", "src/main.java")),
                "the Workspace binding cap narrows the principal's global grants");
        assertEquals(1, jdbcTemplate.queryForObject("SELECT count(*) FROM audit_logs "
                + "WHERE action = 'workspace_agent_bound' AND workspace_id = ? AND resource_id = ?",
                Integer.class, workspaceId, principalId.toString()));

        agentPrincipalService.setWorkspaceCap(userId, workspaceId, principalId, atoms("read"));
        assertEquals(0, jdbcTemplate.queryForObject("SELECT count(*) FROM audit_logs "
                + "WHERE action = 'workspace_agent_cap_updated' AND workspace_id = ? AND resource_id = ?",
                Integer.class, workspaceId, principalId.toString()),
                "repeating the same cap is idempotent and does not duplicate audit");
        agentPrincipalService.setWorkspaceCap(userId, workspaceId, principalId, atoms("read", "write"));
        assertTrue(grantAuthorizationService.allows(request(workspaceId, userId,
                        session, "write", "src/main.java")));
        // 旧断言读 `.getFirst()` 的 template 行；快照写删除后，这里改为"role 行集合不变"的规则断言。
        // 注意：setWorkspaceCap 会经 ensureWorkspaceRoleBinding 物化 **workspace-scope** 角色行
        // （WS_EDITOR 的 atom 子集），所以"global principal grants"必须只比 instance-scope 行；
        // 把 workspace 行算进来会把"cap 变更顺带物化 workspace 角色"误判为"改了全局授权"。
        java.util.Set<String> roleAtomsAfterCap = new java.util.LinkedHashSet<>();
        grantRepository.findBySubjectTypeAndSubjectId(
                        GrantPrincipalPathResolver.AGENT_PRINCIPAL, principalId).stream()
                .filter(grant -> GrantSources.ASSIGNED.equals(grant.getSource()))
                .filter(grant -> !AccessScope.WORKSPACE.equals(grant.getScopeType()))
                .forEach(grant -> grant.getPermissions()
                        .forEach(atom -> roleAtomsAfterCap.add(atom.path("actionClass").asText())));
        assertEquals(expectedPresetAtoms, roleAtomsAfterCap,
                "changing a Workspace cap must not mutate global (instance-scope) principal grants");
        assertEquals(1, jdbcTemplate.queryForObject("SELECT count(*) FROM audit_logs "
                + "WHERE action = 'workspace_agent_cap_updated' AND workspace_id = ? AND resource_id = ?",
                Integer.class, workspaceId, principalId.toString()));

        // B 类（BL-326，2026-11-05）：夹具改走 ensureUserDefault 后，调用者已持有完整 instance USER
        // 默认集（含 network@*），旧用例用 "network" 已不再"超出调用者持有"。原样本 CREATE_OWN_AGENT
        // 随 BL-312（2026-11-09）移除，改用 MEMORY_WRITE_SELF：调用者作为 human USER 持有它，而
        // agent principal（AGENT_USER = 基础集）明确**不**持有 —— "cap 不得超出被绑定 principal 的
        // 授权"的原意不变。
        assertThrows(CpApiException.class, () -> agentPrincipalService.setWorkspaceCap(
                userId, workspaceId, principalId, atoms("MEMORY_WRITE_SELF")),
                "binding caps cannot exceed the principal or operator's current grants");
        assertTrue(grantAuthorizationService.allows(request(workspaceId, userId,
                        session, "write", "src/main.java")),
                "a rejected cap update must leave the prior binding unchanged");

        assertTrue(agentPrincipalService.unbindWorkspace(userId, workspaceId, principalId));
        assertTrue(sessionRepository.findById(session.getId()).isPresent(),
                "Workspace unbind must preserve historical Session rows");
        assertFalse(grantAuthorizationService.allows(request(workspaceId, userId,
                        session, "write", "src/main.java")),
                "unbinding revokes new actions in this Workspace");
        workspaceAgentIds.remove(binding.getId());
        assertEquals(1, jdbcTemplate.queryForObject("SELECT count(*) FROM audit_logs "
                + "WHERE action = 'workspace_agent_unbound' AND workspace_id = ? AND resource_id = ?",
                Integer.class, workspaceId, principalId.toString()));

        // This fixture grants the instance-scoped management atom. That authority is sufficient
        // without workspace context; do not preserve the retired unconditional context refusal.
        assertTrue(agentPrincipalService.disablePrincipal(userId, principalId));
        AgentPrincipal disabled = agentPrincipalRepository.findById(principalId).orElseThrow();
        assertTrue(disabled.getDisabledAt() != null);
        assertEquals(1, jdbcTemplate.queryForObject("SELECT count(*) FROM audit_logs "
                + "WHERE action = 'agent_principal_disabled' AND user_id = ? AND resource_id = ?",
                Integer.class, UUID.fromString(userId), principalId.toString()));
    }

    @Test
    void agentTemplateResolverUsesAuthorizedRawLayersAndFreezesTheResolvedSnapshot() throws Exception {
        User user = userRepository.saveAndFlush(new User("template-scope-" + UUID.randomUUID() + "@test.com",
                "hash", "Template scope test"));
        userId = user.getId().toString();
        // B 类根因（BL-326）：同上 —— createPrincipal 需要调用者持有 instance USER 默认集。
        grantDefaultService.ensureUserDefault(user);
        Workspace workspace = workspaceFixture.createOwnedWorkspace("Template scope workspace", userId);
        workspaceId = workspace.getId();
        workspaceFixture.bindWorkspaceRole(workspaceId.toString(), userId, WorkspaceRole.OWNER);
        // read@*/write@* 已由 ensureUserDefault 物化（uq_grants_role_atom），此测试不再手插。

        String userRoleId = UUID.randomUUID().toString();
        String workspaceRoleId = UUID.randomUUID().toString();
        String instanceRoleId = UUID.randomUUID().toString();
        String userTemplateId = UUID.randomUUID().toString();
        String workspaceTemplateId = UUID.randomUUID().toString();
        String instanceTemplateId = UUID.randomUUID().toString();
        ConfigEntity userRoles = saveTemplateConfig("user", UUID.fromString(userId), null, "presets",
                roleConfig(userRoleId, "User role", atoms("read", "write")).toString());
        ConfigEntity userTemplates = saveTemplateConfig("user", UUID.fromString(userId), null, "templates",
                templateConfig(userTemplateId, "User template", userRoleId, "user prompt v1").toString());
        saveTemplateConfig("workspace", null, workspaceId, "presets",
                roleConfig(workspaceRoleId, "Workspace role", atoms("read")).toString());
        saveTemplateConfig("workspace", null, workspaceId, "templates",
                templateConfig(workspaceTemplateId, "Workspace template", workspaceRoleId, "workspace prompt").toString());
        saveTemplateConfig("instance", null, null, "presets",
                roleConfig(instanceRoleId, "Instance role", atoms("read")).toString());
        saveTemplateConfig("instance", null, null, "templates",
                templateConfig(instanceTemplateId, "Instance template", instanceRoleId, "instance prompt").toString());

        AgentTemplateService.ResolvedTemplate userTemplate = agentTemplateService.resolveForCreation(
                userId, workspaceId.toString(), userTemplateId);
        assertEquals("user", userTemplate.sourceLayer());
        assertEquals("User role", userTemplate.snapshot().path("presetName").asText());
        assertEquals("user prompt v1", userTemplate.snapshot().path("systemPrompt").asText());
        assertEquals("openai", userTemplate.snapshot().path("provider").asText());
        assertEquals("test-model", userTemplate.snapshot().path("model").asText());
        AgentTemplateService.ResolvedTemplate workspaceTemplate = agentTemplateService.resolveForCreation(
                userId, workspaceId.toString(), workspaceTemplateId);
        assertEquals("workspace", workspaceTemplate.sourceLayer());
        assertEquals("Workspace role", workspaceTemplate.snapshot().path("presetName").asText());
        assertThrows(CpApiException.class, () -> agentTemplateService.resolveForCreation(
                        userId, workspaceId.toString(), instanceTemplateId),
                "non-admin users cannot enumerate or select instance templates");
        AgentTemplateService.ResolvedTemplate defaultTemplate = agentTemplateService.resolveForCreation(
                userId, workspaceId.toString(), null);
        assertEquals("default", defaultTemplate.sourceLayer());
        // PLAN-0610 W4b: the default snapshot is the caller's materialized atom set. The fixture user
        // holds the WS_OWNER binding, so the default carries the owner rings (design #23/#27: the
        // workspace usage atoms are materialized, only capability atoms are not).
        // PLAN-0651 M2 T2.1 widened WS_OWNER (adds N5–N9) — compare as a SET derived from the
        // catalog, not as an ordered literal, so the next widening does not re-break this assertion.
        java.util.Set<String> defaultAtoms = new java.util.LinkedHashSet<>();
        defaultTemplate.snapshot().path("permissions")
                .forEach(atom -> defaultAtoms.add(atom.path("actionClass").asText()));
        // B 类（BL-326）：夹具现在走生产注册路径（ensureUserDefault），调用者同时持有 instance USER
        // 默认集与 WS_OWNER 工作区环，default 快照就是两者的并集。期望从目录派生（不写字面量）。
        java.util.Set<String> expectedDefaultAtoms = new java.util.LinkedHashSet<>(
                PresetAtomExpectations.materializedAtoms(SystemGrantPresetCatalog.USER));
        expectedDefaultAtoms.addAll(
                PresetAtomExpectations.materializedAtoms(SystemGrantPresetCatalog.WS_OWNER));
        assertEquals(expectedDefaultAtoms, defaultAtoms,
                "no selected template preserves the bare-default grant behavior (catalog-derived set: "
                        + "instance USER ∪ workspace WS_OWNER)");

        AgentPrincipal principal = agentPrincipalService.createPrincipal(
                userId, "TemplateBoundPrincipal", userTemplateId, userTemplate.snapshot());
        principalId = principal.getId();
        ConfigEntity updatedUserTemplates = configJpaRepository.findById(userTemplates.getId()).orElseThrow();
        updatedUserTemplates.setConfigValue(templateConfig(
                userTemplateId, "User template", userRoleId, "user prompt v2").toString());
        configJpaRepository.saveAndFlush(updatedUserTemplates);
        assertEquals("user prompt v2", agentTemplateService.resolveForCreation(
                userId, workspaceId.toString(), userTemplateId).snapshot().path("systemPrompt").asText());
        assertEquals("user prompt v1", agentPrincipalRepository.findById(principalId).orElseThrow()
                        .getTemplateSnapshot().path("systemPrompt").asText(),
                "existing principal snapshots must not follow later ConfigService changes");

        ConfigEntity updatedUserRoles = configJpaRepository.findById(userRoles.getId()).orElseThrow();
        updatedUserRoles.setConfigValue(roleConfig(userRoleId, "Updated user role", atoms("read")).toString());
        configJpaRepository.saveAndFlush(updatedUserRoles);
        AgentTemplateService.ResolvedTemplate changedRole = agentTemplateService.resolveForCreation(
                userId, workspaceId.toString(), userTemplateId);
        assertEquals("Updated user role", changedRole.snapshot().path("presetName").asText());
        assertEquals(atoms("read"), changedRole.snapshot().path("permissions"));
        assertEquals("User role", agentPrincipalRepository.findById(principalId).orElseThrow()
                        .getTemplateSnapshot().path("presetName").asText(),
                "existing principal role snapshots must not follow later role config changes");
        updatedUserRoles.setConfigValue(roleConfig(userRoleId, "User role", atoms("read", "write")).toString());
        configJpaRepository.saveAndFlush(updatedUserRoles);

        updatedUserTemplates.setConfigValue(templateConfig(
                userTemplateId, "User template", workspaceRoleId, "invalid cross-layer role reference").toString());
        configJpaRepository.saveAndFlush(updatedUserTemplates);
        assertThrows(CpApiException.class, () -> agentTemplateService.resolveForCreation(
                        userId, workspaceId.toString(), userTemplateId),
                "template role references must resolve within the template's own config layer");
        updatedUserTemplates.setConfigValue(templateConfig(
                userTemplateId, "User template", userRoleId, "user prompt v2").toString());
        configJpaRepository.saveAndFlush(updatedUserTemplates);

        ArrayNode invalidTemplates = templateConfig(userTemplateId, "User template", userRoleId, "user prompt v2");
        ((ObjectNode) invalidTemplates.get(0)).put("unexpected", true);
        updatedUserTemplates.setConfigValue(invalidTemplates.toString());
        configJpaRepository.saveAndFlush(updatedUserTemplates);
        assertThrows(CpApiException.class, () -> agentTemplateService.resolveForCreation(
                        userId, workspaceId.toString(), userTemplateId),
                "template config with unknown fields must fail schema validation");
        updatedUserTemplates.setConfigValue(templateConfig(
                userTemplateId, "User template", userRoleId, "user prompt v2").toString());
        configJpaRepository.saveAndFlush(updatedUserTemplates);

        ArrayNode duplicatedTemplates = (ArrayNode) objectMapper.readTree(updatedUserTemplates.getConfigValue());
        duplicatedTemplates.add(duplicatedTemplates.get(0).deepCopy());
        updatedUserTemplates.setConfigValue(duplicatedTemplates.toString());
        configJpaRepository.saveAndFlush(updatedUserTemplates);
        assertThrows(CpApiException.class, () -> agentTemplateService.resolveForCreation(
                        userId, workspaceId.toString(), userTemplateId),
                "template IDs must be unique within each readable config layer");
        updatedUserTemplates.setConfigValue(templateConfig(
                userTemplateId, "User template", userRoleId, "user prompt v2").toString());
        configJpaRepository.saveAndFlush(updatedUserTemplates);

        ArrayNode duplicatedRoles = (ArrayNode) objectMapper.readTree(updatedUserRoles.getConfigValue());
        duplicatedRoles.add(duplicatedRoles.get(0).deepCopy());
        updatedUserRoles.setConfigValue(duplicatedRoles.toString());
        configJpaRepository.saveAndFlush(updatedUserRoles);
        assertThrows(CpApiException.class, () -> agentTemplateService.resolveForCreation(
                        userId, workspaceId.toString(), userTemplateId),
                "role IDs must be unique within the template's config layer");
        updatedUserRoles.setConfigValue(roleConfig(userRoleId, "User role", atoms("read", "write")).toString());
        configJpaRepository.saveAndFlush(updatedUserRoles);

        ArrayNode shadowingTemplates = (ArrayNode) objectMapper.readTree(
                configJpaRepository.findByWorkspaceIdAndDomainAndConfigKey(workspaceId, "agent-config", "templates")
                        .orElseThrow().getConfigValue());
        shadowingTemplates.add(templateConfig(
                userTemplateId, "Shadow template", workspaceRoleId, "shadow prompt").get(0));
        ConfigEntity workspaceTemplates = configJpaRepository.findByWorkspaceIdAndDomainAndConfigKey(
                workspaceId, "agent-config", "templates").orElseThrow();
        workspaceTemplates.setConfigValue(shadowingTemplates.toString());
        configJpaRepository.saveAndFlush(workspaceTemplates);
        assertThrows(CpApiException.class, () -> agentTemplateService.resolveForCreation(
                        userId, workspaceId.toString(), userTemplateId),
                "visible duplicate template IDs must fail rather than silently choose a layer");

        // PLAN-0610 W4a: the instance template layer is readable with cap:instance:admin, which a
        // binding provides (the retired users.role column no longer authorizes).
        grantInstanceAdmin(UUID.fromString(userId));
        AgentTemplateService.ResolvedTemplate instanceTemplate = agentTemplateService.resolveForCreation(
                userId, null, instanceTemplateId);
        assertEquals("instance", instanceTemplate.sourceLayer());
    }

    /**
     * task-81 / G-2；请求侧的相对工具路径现在换算成与授予行<b>同一个</b> {@code fs:<wsId>/<rel>}
     * 声明键 ⇒ 「授予某个路径前缀」真正按路径生效（正 1/正 2），换不出的形态保持原串、由求交与
     * 硬门双拒（反 1）。
     */
    @Test
    void grantedPathPrefixesGovernRelativeToolPaths() {
        seedPrefixFixture();
        String sessionId = prefixSessionId;
        setBindingCap(workspaceId, atomWithResource(ToolFaceRegistry.ACTION_READ,
                "fs:" + workspaceId + "/src"));

        assertTrue(readFileAllowed("src/app.ts", sessionId),
                "正 1：授予 fs:<ws>/src 覆盖 src 下的相对路径");
        assertFalse(readFileAllowed("docs/b.md", sessionId),
                "正 2：同一授予不覆盖其它前缀 —— 声明键是路径前缀，不是通配");
        assertFalse(readFileAllowed("src/../secret/x", sessionId),
                "反 1：点段换算不出声明键 ⇒ 求交 fail-closed");
        assertFalse(readFileAllowed("../outside.ts", sessionId),
                "反 1：越界点段同样不换算");
        assertFalse(readFileAllowed("C:\\outside\\secret", sessionId),
                "绝对宿主路径不参与相对换算，也不被相对前缀覆盖");
    }

    /**
     * task-81 / G-2 反 2：授予侧停在老形态（相对模式串）时请求侧已是声明键 ⇒ 不可比 ⇒ <b>拒绝</b>。
     * 这是本次收紧的一处语义（相对模式串不再覆盖文件工具路径），因此配一条通配对照证明拒绝来自
     * 授予形态而不是「读工具被整体拒」。
     */
    @Test
    void relativeGrantPatternsNoLongerMatchDeclarationKeyRequests() {
        seedPrefixFixture();
        String sessionId = prefixSessionId;
        setBindingCap(workspaceId, atomWithResource(ToolFaceRegistry.ACTION_READ, "src/*"));
        assertFalse(readFileAllowed("src/app.ts", sessionId),
                "反 2：相对模式串授予不覆盖声明键请求（fail-closed）");

        setBindingCap(workspaceId, atoms(ToolFaceRegistry.ACTION_READ, ToolFaceRegistry.ACTION_EXEC));
        assertTrue(readFileAllowed("src/app.ts", sessionId),
                "对照：通配 cap 仍走原匹配器 —— 上面那条拒绝来自授予形态");
    }

    /**
     * task-81 / G-2 边界：声明键换算<b>只</b>对 workspace 文件工具做。{@code execute_command} 的
     * {@code command} 是解释器输入，不是路径，把它拼进 {@code fs:} 命名空间会放宽授权 ⇒ 不换算，
     * 于是声明键授予覆盖不到它（fail-closed），通配授予照旧放行。
     */
    @Test
    void nonFileToolsAreNeverRewrittenIntoTheFileNamespace() {
        seedPrefixFixture();
        String sessionId = prefixSessionId;
        setBindingCap(workspaceId, atomWithResource(ToolFaceRegistry.ACTION_EXEC,
                "fs:" + workspaceId + "/src"));
        String commandBody = "{\"params\":{\"arguments\":{\"command\":\"src/run.sh\"}}}";
        assertFalse(policyEngine.allowsByGrant(PolicyContext.EMPTY, "execute_command", commandBody,
                        sessionId, userId, workspaceId.toString(), false),
                "解释器输入不做声明键换算 ⇒ 路径前缀授予覆盖不到命令");

        setBindingCap(workspaceId, atoms(ToolFaceRegistry.ACTION_READ, ToolFaceRegistry.ACTION_EXEC));
        assertTrue(policyEngine.allowsByGrant(PolicyContext.EMPTY, "execute_command", commandBody,
                        sessionId, userId, workspaceId.toString(), false),
                "对照：通配执行原子照旧放行同一请求");
    }

    /**
     * PLAN-0610 W4a (round-3 P1-4): the instance template layer is gated by the
     * {@code cap:instance:admin} capability, which comes from a role binding — the retired
     * {@code users.role} column no longer authorizes anything.
     */
    private void grantInstanceAdmin(UUID userId) {
        GrantPreset adminRole = accessRoleRepository.findByName(SystemGrantPresetCatalog.ADMIN)
                .orElseThrow();
        // One instance tier per subject: replace the registration USER binding before materializing,
        // otherwise the union of two tiers re-materializes atoms that already exist.
        bindingRepository.deleteAll(bindingRepository.findBySubjectTypeAndSubjectIdAndScopeType(
                "user", userId, AccessScope.INSTANCE));
        bindingRepository.flush();
        bindingRepository.save(new GrantPresetBinding(adminRole.getId(), "user", userId,
                AccessScope.INSTANCE, null, userId));
        // B 类（BL-326，2026-11-05）：必须**物化** ADMIN 的行动作原子（N2 READ_INSTANCE_CONTENT 等）。
        // 旧注释说"夹具已手写同原子行、capability 从绑定解析"——但 cap:instance:admin 是 capability，
        // 而实例层模板读取判定的是**行动作原子** `READ_INSTANCE_CONTENT`（AgentTemplateService:249 →
        // requesterAuthority.holdsActionAtom），它只认 grants 行；夹具只手写过 read/write，于是判定为
        // 不可读 → "No readable Agent template matches the selected ID"。物化是生产同一路径。
        materializer.materializeSubject("user", userId, userId, null);
        bindingRepository.flush();
        authzContext.invalidate(userId);
        // B 类（BL-326）：本测试在换绑定**之前**已经求值过 capability（第 571 行的默认模板解析），
        // 单主体 invalidate 不一定覆盖动作原子缓存 ⇒ 全量失效，否则实例层读取仍拿旧结果。
        authzContext.invalidateAll();
    }

    private ArrayNode roleConfig(String id, String name, ArrayNode permissions) {
        ObjectNode role = objectMapper.createObjectNode();
        role.put("id", id);
        role.put("name", name);
        role.set("permissions", permissions);
        ArrayNode result = objectMapper.createArrayNode();
        result.add(role);
        return result;
    }

    private ArrayNode templateConfig(String id, String name, String roleId, String systemPrompt) {
        ObjectNode template = objectMapper.createObjectNode();
        template.put("id", id);
        template.put("name", name);
        template.put("description", name + " description");
        template.put("systemPrompt", systemPrompt);
        template.put("toolMode", "workspace");
        template.put("provider", "openai");
        template.put("model", "test-model");
        template.put("presetId", roleId);
        ArrayNode result = objectMapper.createArrayNode();
        result.add(template);
        return result;
    }

    private Session saveAgentSession(UUID wsId, String ownerId, String title, ArrayNode cap) {
        Session session = new Session(wsId.toString(), ownerId, title);
        session.setId(UUID.randomUUID());
        ObjectNode snapshot = objectMapper.createObjectNode();
        snapshot.putObject("values");
        session.setConfigSnapshot(snapshot);
        Session saved = sessionRepository.save(session);
        bindPrimaryParticipant(saved.getId().toString(), principalId.toString());
        sessionIds.add(saved.getId());
        return saved;
    }

    private ChatRun saveActingRun(Session session, UUID actingUserId) {
        UUID runId = UUID.randomUUID();
        ChatRun run = new ChatRun(runId.toString(), session.getId().toString(),
                actingUserId.toString(), workspaceId.toString(), "acting-" + runId,
                "a".repeat(64), "provider", "model", "workspace", "running");
        run.setAgentPrincipalId(principalId);
        ChatRun saved = chatRunRepository.saveAndFlush(run);
        chatRunIds.add(saved.getId());
        return saved;
    }

    private Session saveDerivedSession(UUID wsId, String ownerId, Session parent, ChatRun parentRun,
                                       String kind, ArrayNode cap) {
        Session session = new Session(wsId.toString(), ownerId, kind + " agent");
        session.setId(UUID.randomUUID());
        ObjectNode snapshot = objectMapper.createObjectNode();
        snapshot.putObject("values");
        session.setConfigSnapshot(snapshot);
        session.setSpawnedFromSessionId(parent.getId());
        session.setSpawnedFromRunId(parentRun.getId());
        session.setSpawnedAt(Instant.now());
        session.setKind(kind);
        Session saved = sessionRepository.save(session);
        bindPrimaryParticipant(saved.getId().toString(), principalId.toString());
        sessionIds.add(saved.getId());
        return saved;
    }

    private void bindPrincipal(UUID workspace, ArrayNode cap) {
        WorkspaceAgent binding = workspaceAgentRepository.saveAndFlush(
                new WorkspaceAgent(principalId.toString(), workspace.toString(), cap));
        workspaceAgentIds.add(binding.getId());
    }

    private void setBindingCap(UUID workspace, ArrayNode cap) {
        WorkspaceAgent binding = workspaceAgentRepository.findById(
                new WorkspaceAgentId(principalId, workspace)).orElseThrow();
        binding.setPermissionsSnapshot(cap);
        workspaceAgentRepository.saveAndFlush(binding);
    }

    private ConfigEntity saveTemplateConfig(String layer, UUID ownerUserId, UUID ownerWorkspaceId,
                                            String key, String value) {
        if ("instance".equals(layer)) {
            // PLAN-0625 (V97/V98) seeds the instance layer with the guard role + template, and
            // uq_config_instance_scope allows exactly one (domain, config_key) row per layer — a blind
            // insert therefore dies on the product seed. Merge the fixture's entries into the existing
            // document instead of assuming an empty layer (0566 precedent), and restore it afterwards.
            var seeded = configJpaRepository.findByLayerAndDomainAndConfigKey(layer, "agent-config", key);
            if (seeded.isPresent()) {
                return mergeIntoSeededConfig(seeded.get(), value);
            }
        }
        ConfigEntity entity = new ConfigEntity();
        entity.setLayer(layer);
        entity.setUserId(ownerUserId);
        entity.setWorkspaceId(ownerWorkspaceId);
        entity.setDomain("agent-config");
        entity.setConfigKey(key);
        entity.setConfigValue(value);
        entity.setUpdatedBy("test-fixture");
        ConfigEntity saved = configJpaRepository.saveAndFlush(entity);
        configIds.add(saved.getId());
        return saved;
    }

    /**
     * Appends the fixture entries whose {@code id} is not already present. Idempotent on purpose: the
     * fixture must not depend on how many entries a future seed ships.
     */
    private ConfigEntity mergeIntoSeededConfig(ConfigEntity seeded, String fixtureDocument) {
        try {
            var merged = (ArrayNode) objectMapper.readTree(seeded.getConfigValue());
            for (var addition : (ArrayNode) objectMapper.readTree(fixtureDocument)) {
                boolean present = false;
                for (var existing : merged) {
                    if (existing.path("id").asText().equals(addition.path("id").asText())) {
                        present = true;
                        break;
                    }
                }
                if (!present) {
                    merged.add(addition);
                }
            }
            mergedConfigOriginals.putIfAbsent(seeded.getId(), seeded.getConfigValue());
            seeded.setConfigValue(merged.toString());
            seeded.setUpdatedBy("test-fixture");
            return configJpaRepository.saveAndFlush(seeded);
        } catch (tools.jackson.core.JacksonException | ClassCastException cause) {
            throw new IllegalStateException(
                    "Seeded agent-config document is not a JSON array: id=" + seeded.getId(), cause);
        }
    }

    /**
     * task-81 / G-2：三个声明键用例的公共前置。OWNER 用户 + 直连工作区 + 稳定 Agent principal
     * （其 Workspace binding cap 就是本组用例收窄的那一层，见 {@code setBindingCap}）。
     *
     * <p>三层参与方路径都是通配：用户侧 OWNER 角色 + 显式 grant、会话 cap、binding cap；因此下面
     * 每条用例只把 <b>binding cap</b> 换成 {@code fs:} 声明键 —— 求交后路径前缀才真正生效，
     * 与 {@code stablePrincipalCapsAndWorkspaceBindingControlAgentActions} 收窄 {@code src/*} 的
     * 做法同源。</p>
     */
    private void seedPrefixFixture() {
        User user = userRepository.save(new User("grant-prefix-" + UUID.randomUUID() + "@test.com",
                "hash", "Grant prefix test"));
        userId = user.getId().toString();
        Workspace workspace = workspaceFixture.createOwnedWorkspace("Grant prefix test", userId);
        workspaceId = workspace.getId();
        workspaceFixture.bindWorkspaceRole(workspaceId.toString(), userId, WorkspaceRole.OWNER);
        AgentPrincipal principal = TestAgentPrincipals.newUserAgentPrincipal(UUID.fromString(userId));
        principal.setName("Grant prefix agent");
        principal.setCreatedByUserId(userId);
        principal.setTemplateSnapshot(objectMapper.createObjectNode());
        principalId = agentPrincipalRepository.saveAndFlush(principal).getId();
        bindPrincipal(workspaceId, atoms(ToolFaceRegistry.ACTION_READ, ToolFaceRegistry.ACTION_EXEC));
        addGrant(GrantPrincipalPathResolver.AGENT_PRINCIPAL, principalId, "assigned", null, null,
                atoms(ToolFaceRegistry.ACTION_READ, ToolFaceRegistry.ACTION_EXEC));
        prefixSessionId = saveAgentSession(workspaceId, userId, "Prefix agent",
                atoms(ToolFaceRegistry.ACTION_READ, ToolFaceRegistry.ACTION_EXEC)).getId().toString();
    }

    /** 读工具请求（相对路径形态），走 Agent 路径（三层求交，含 binding cap 层）。 */
    private boolean readFileAllowed(String path, String sessionId) {
        String body = "{\"params\":{\"arguments\":{\"path\":\"" + path.replace("\\", "\\\\")
                + "\"}}}";
        return policyEngine.allowsByGrant(PolicyContext.EMPTY, "read_file", body, sessionId, userId,
                workspaceId.toString(), false);
    }

    private UUID addGrant(String subjectType, UUID subjectId, String source,
                          String granterType, UUID granterId, ArrayNode permissions) {
        AuthorizationGrant grant = new AuthorizationGrant();
        grant.setId(UUID.randomUUID());
        grant.setSubjectType(subjectType);
        grant.setSubjectId(subjectId);
        grant.setGranterType(granterType);
        grant.setGranterId(granterId);
        grant.setSource(source);
        grant.setPermissions(permissions);
        UUID savedId = grantRepository.save(grant).getId();
        grantIds.add(savedId);
        return savedId;
    }

    private ArrayNode atoms(String... actionClasses) {
        ArrayNode permissions = objectMapper.createArrayNode();
        for (String actionClass : actionClasses) {
            ObjectNode atom = objectMapper.createObjectNode();
            atom.put("actionClass", actionClass);
            permissions.add(atom);
        }
        return permissions;
    }

    private ArrayNode atomWithResource(String actionClass, String resource) {
        ArrayNode permissions = objectMapper.createArrayNode();
        ObjectNode atom = objectMapper.createObjectNode();
        atom.put("actionClass", actionClass);
        atom.put("resource", resource);
        permissions.add(atom);
        return permissions;
    }

    private static PolicyRequest request(UUID wsId, String ownerId, Session session,
                                         String actionClass, String resource) {
        return new PolicyRequest("write_file", List.of(actionClass), List.of(resource), ToolShape.STRUCTURED,
                ownerId, wsId.toString(), session.getId().toString(), null, null);
    }
}
