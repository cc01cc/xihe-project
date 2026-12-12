package com.cc01cc.p.xihe.cp.policy;

import com.cc01cc.p.xihe.cp.support.TestWorkspaceCleanup;
import com.cc01cc.p.xihe.cp.support.TestAgentPrincipals;
import com.cc01cc.p.xihe.cp.integration.TestDataFactory;
import com.cc01cc.p.xihe.cp.integration.WorkspaceFixture;
import com.cc01cc.p.xihe.cp.AbstractReusableIntegrationTest;
import com.cc01cc.p.xihe.cp.auth.AgentRunTokenAuthentication;
import com.cc01cc.p.xihe.cp.auth.AgentRunTokenService;
import com.cc01cc.p.xihe.cp.principal.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.principal.entity.AgentTemplate;
import com.cc01cc.p.xihe.cp.principal.entity.AgentTemplatePreset;
import com.cc01cc.p.xihe.cp.policy.entity.AuthorizationGrant;
import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.policy.entity.GrantPreset;
import com.cc01cc.p.xihe.cp.policy.entity.GrantPresetBinding;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceAgent;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceAgentId;
import com.cc01cc.p.xihe.cp.workspace.entity.Workspace;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceRole;
import com.cc01cc.p.xihe.cp.principal.repository.AgentPrincipalRepository;
import com.cc01cc.p.xihe.cp.principal.repository.AgentTemplatePresetRepository;
import com.cc01cc.p.xihe.cp.principal.repository.AgentTemplateRepository;
import com.cc01cc.p.xihe.cp.policy.repository.AuthorizationGrantRepository;
import com.cc01cc.p.xihe.cp.chat.repository.ChatRunRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionRepository;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceAgentRepository;
import com.cc01cc.p.xihe.cp.auth.repository.UserRepository;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceRepository;
import com.cc01cc.p.xihe.cp.principal.service.AgentPrincipalService;
import com.cc01cc.p.xihe.cp.principal.service.AgentTemplateService;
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
    private AgentTemplateRepository agentTemplateRepository;
    @Autowired
    private AgentTemplatePresetRepository agentTemplatePresetRepository;
    @Autowired
    private com.cc01cc.p.xihe.cp.policy.repository.GrantPresetRepository accessRoleRepository;
    @Autowired
    private com.cc01cc.p.xihe.cp.policy.repository.GrantPresetBindingRepository bindingRepository;
    @Autowired
    private PresetGrantMaterializer materializer;
    @Autowired
    private AuthzContext authzContext;
    @Autowired
    private JdbcTemplate jdbcTemplate;
    @Autowired
    private AgentRunTokenService agentRunTokens;
    private String userId;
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
    private final List<UUID> templateIds = new ArrayList<>();
    private final List<UUID> presetIds = new ArrayList<>();
    @AfterEach
    void cleanFixtures() {
        SecurityContextHolder.clearContext();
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
        agentTemplateRepository.deleteAllById(templateIds);
        templateIds.clear();
        agentTemplatePresetRepository.deleteAllById(presetIds);
        presetIds.clear();
        if (unjoinedWorkspaceId != null) {
            TestWorkspaceCleanup.deleteWorkspace(jdbcTemplate, unjoinedWorkspaceId);
        }
        if (workspaceId != null) {
            workspaceFixture.unbindWorkspace(workspaceId);
            TestWorkspaceCleanup.deleteWorkspace(jdbcTemplate, workspaceId);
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
        grantDefaultService.ensureUserDefault(user);
        Workspace workspace = workspaceFixture.createOwnedWorkspace("Principal lifecycle", userId);
        workspaceId = workspace.getId();
        workspaceFixture.bindWorkspaceRole(workspaceId.toString(), userId, WorkspaceRole.OWNER);
        addGrant("user", UUID.fromString(userId), "assigned", null, null,
                atoms("MANAGE_WORKSPACE_AGENTS"));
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
        grantDefaultService.ensureUserDefault(user);
        Workspace workspace = workspaceFixture.createOwnedWorkspace("Template scope workspace", userId);
        workspaceId = workspace.getId();
        workspaceFixture.bindWorkspaceRole(workspaceId.toString(), userId, WorkspaceRole.OWNER);
        UUID userRoleId = UUID.randomUUID();
        UUID workspaceRoleId = UUID.randomUUID();
        UUID instanceRoleId = UUID.randomUUID();
        UUID userTemplateId = UUID.randomUUID();
        UUID workspaceTemplateId = UUID.randomUUID();
        UUID instanceTemplateId = UUID.randomUUID();
        UUID userPresetRowId = createTablePreset(
                AgentTemplate.SCOPE_USER, UUID.fromString(userId), userRoleId, "User role", "read", "write");
        UUID userTemplateRowId = createTableTemplate(
                userTemplateId, AgentTemplate.SCOPE_USER, UUID.fromString(userId),
                "User template", userRoleId, "user prompt v1");
        createTablePreset(
                AgentTemplate.SCOPE_WORKSPACE, workspaceId, workspaceRoleId, "Workspace role", "read");
        createTableTemplate(
                workspaceTemplateId, AgentTemplate.SCOPE_WORKSPACE, workspaceId,
                "Workspace template", workspaceRoleId, "workspace prompt");
        createTablePreset(
                AgentTemplate.SCOPE_INSTANCE, null, instanceRoleId, "Instance role", "read");
        createTableTemplate(
                instanceTemplateId, AgentTemplate.SCOPE_INSTANCE, null,
                "Instance template", instanceRoleId, "instance prompt");
        AgentTemplateService.ResolvedTemplate userTemplate = agentTemplateService.resolveForCreation(
                userId, workspaceId.toString(), userTemplateId.toString());
        assertEquals("user", userTemplate.sourceLayer());
        assertEquals("User role", userTemplate.snapshot().path("presetName").asText());
        assertEquals("user prompt v1", userTemplate.snapshot().path("systemPrompt").asText());
        assertEquals("openai", userTemplate.snapshot().path("provider").asText());
        assertEquals("test-model", userTemplate.snapshot().path("model").asText());
        AgentTemplateService.ResolvedTemplate workspaceTemplate = agentTemplateService.resolveForCreation(
                userId, workspaceId.toString(), workspaceTemplateId.toString());
        assertEquals("workspace", workspaceTemplate.sourceLayer());
        assertEquals("Workspace role", workspaceTemplate.snapshot().path("presetName").asText());
        assertThrows(CpApiException.class, () -> agentTemplateService.resolveForCreation(
                        userId, workspaceId.toString(), instanceTemplateId.toString()),
                "non-admin users cannot enumerate or select instance templates");
        AgentTemplateService.ResolvedTemplate defaultTemplate = agentTemplateService.resolveForCreation(
                userId, workspaceId.toString(), null);
        assertEquals("default", defaultTemplate.sourceLayer());
        java.util.Set<String> defaultAtoms = new java.util.LinkedHashSet<>();
        defaultTemplate.snapshot().path("permissions")
                .forEach(atom -> defaultAtoms.add(atom.path("actionClass").asText()));
        java.util.Set<String> expectedDefaultAtoms = new java.util.LinkedHashSet<>(
                PresetAtomExpectations.materializedAtoms(SystemGrantPresetCatalog.USER));
        expectedDefaultAtoms.addAll(
                PresetAtomExpectations.materializedAtoms(SystemGrantPresetCatalog.WS_OWNER));
        assertEquals(expectedDefaultAtoms, defaultAtoms,
                "no selected template preserves the bare-default grant behavior (catalog-derived set: "
                        + "instance USER ∪ workspace WS_OWNER)");
        AgentPrincipal principal = agentPrincipalService.createPrincipal(
                userId, "TemplateBoundPrincipal", userTemplateId.toString(), userTemplate.snapshot());
        principalId = principal.getId();
        AgentTemplate updatedUserTemplate = agentTemplateRepository.findById(userTemplateRowId).orElseThrow();
        updatedUserTemplate.setSystemPrompt("user prompt v2");
        agentTemplateRepository.saveAndFlush(updatedUserTemplate);
        assertEquals("user prompt v2", agentTemplateService.resolveForCreation(
                userId, workspaceId.toString(), userTemplateId.toString())
                .snapshot().path("systemPrompt").asText());
        assertEquals("user prompt v1", agentPrincipalRepository.findById(principalId).orElseThrow()
                        .getTemplateSnapshot().path("systemPrompt").asText(),
                "existing principal snapshots must not follow later template table changes");
        AgentTemplatePreset updatedUserPreset = agentTemplatePresetRepository.findById(userPresetRowId)
                .orElseThrow();
        updatedUserPreset.setName("Updated user role");
        updatedUserPreset.setPermissions(atoms("read"));
        agentTemplatePresetRepository.saveAndFlush(updatedUserPreset);
        AgentTemplateService.ResolvedTemplate changedRole = agentTemplateService.resolveForCreation(
                userId, workspaceId.toString(), userTemplateId.toString());
        assertEquals("Updated user role", changedRole.snapshot().path("presetName").asText());
        assertEquals(atoms("read"), changedRole.snapshot().path("permissions"));
        assertEquals("User role", agentPrincipalRepository.findById(principalId).orElseThrow()
                        .getTemplateSnapshot().path("presetName").asText(),
                "existing principal role snapshots must not follow later preset table changes");
        updatedUserTemplate.setPresetId(workspaceRoleId);
        agentTemplateRepository.saveAndFlush(updatedUserTemplate);
        assertThrows(CpApiException.class, () -> agentTemplateService.resolveForCreation(
                        userId, workspaceId.toString(), userTemplateId.toString()),
                "template preset references must resolve within the template's own scope");
        updatedUserTemplate.setPresetId(userRoleId);
        agentTemplateRepository.saveAndFlush(updatedUserTemplate);
        grantInstanceAdmin(UUID.fromString(userId));
        AgentTemplateService.ResolvedTemplate instanceTemplate = agentTemplateService.resolveForCreation(
                userId, null, instanceTemplateId.toString());
        assertEquals("instance", instanceTemplate.sourceLayer());
    }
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
    private void grantInstanceAdmin(UUID userId) {
        GrantPreset adminRole = accessRoleRepository.findByName(SystemGrantPresetCatalog.ADMIN)
                .orElseThrow();
        bindingRepository.deleteAll(bindingRepository.findBySubjectTypeAndSubjectIdAndScopeType(
                "user", userId, AccessScope.INSTANCE));
        bindingRepository.flush();
        bindingRepository.save(new GrantPresetBinding(adminRole.getId(), "user", userId,
                AccessScope.INSTANCE, null, userId));
        materializer.materializeSubject("user", userId, userId, null);
        bindingRepository.flush();
        authzContext.invalidate(userId);
        authzContext.invalidateAll();
    }
    private UUID createTablePreset(String scope, UUID scopeId, UUID presetId, String name,
                                   String... actionClasses) {
        AgentTemplatePreset preset = new AgentTemplatePreset();
        preset.setScope(scope);
        preset.setScopeId(scopeId);
        preset.setPresetId(presetId);
        preset.setName(name);
        preset.setPermissions(atoms(actionClasses));
        UUID rowId = agentTemplatePresetRepository.saveAndFlush(preset).getId();
        presetIds.add(rowId);
        return rowId;
    }
    private UUID createTableTemplate(UUID templateId, String scope, UUID scopeId, String name,
                                     UUID presetId, String systemPrompt) {
        AgentTemplate template = new AgentTemplate();
        template.setId(templateId);
        template.setScope(scope);
        template.setScopeId(scopeId);
        template.setName(name);
        template.setDescription(name + " description");
        template.setSystemPrompt(systemPrompt);
        template.setDefaultGrants(atoms("read"));
        template.setPresetId(presetId);
        template.setModelIntent(objectMapper.createObjectNode()
                .put("provider", "openai")
                .put("model", "test-model"));
        UUID rowId = agentTemplateRepository.saveAndFlush(template).getId();
        templateIds.add(rowId);
        return rowId;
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
