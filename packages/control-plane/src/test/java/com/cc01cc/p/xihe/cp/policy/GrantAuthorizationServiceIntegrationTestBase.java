package com.cc01cc.p.xihe.cp.policy;

import com.cc01cc.p.xihe.cp.support.TestWorkspaceCleanup;
import com.cc01cc.p.xihe.cp.support.TestAgentPrincipals;
import com.cc01cc.p.xihe.cp.integration.WorkspaceFixture;
import com.cc01cc.p.xihe.cp.AbstractReusableIntegrationTest;
import com.cc01cc.p.xihe.cp.auth.AgentRunTokenService;
import com.cc01cc.p.xihe.cp.principal.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.principal.entity.AgentTemplate;
import com.cc01cc.p.xihe.cp.principal.entity.AgentTemplatePreset;
import com.cc01cc.p.xihe.cp.policy.entity.AuthorizationGrant;
import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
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
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.context.SecurityContextHolder;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

abstract class GrantAuthorizationServiceIntegrationTestBase extends AbstractReusableIntegrationTest {
    @Autowired
    GrantAuthorizationService grantAuthorizationService;

    @Autowired
    GrantDefaultService grantDefaultService;

    @Autowired
    PolicyEngine policyEngine;

    @Autowired
    AgentPrincipalRepository agentPrincipalRepository;

    @Autowired
    AuthorizationGrantRepository grantRepository;

    @Autowired
    WorkspaceAgentRepository workspaceAgentRepository;

    @Autowired
    ChatRunRepository chatRunRepository;

    @Autowired
    SessionRepository sessionRepository;

    @Autowired
    WorkspaceRepository workspaceRepository;

    @Autowired
    WorkspaceFixture workspaceFixture;

    @Autowired
    UserRepository userRepository;

    @Autowired
    ObjectMapper objectMapper;

    @Autowired
    AgentPrincipalService agentPrincipalService;

    @Autowired
    AgentTemplateService agentTemplateService;

    @Autowired
    AgentTemplateRepository agentTemplateRepository;

    @Autowired
    AgentTemplatePresetRepository agentTemplatePresetRepository;

    @Autowired
    com.cc01cc.p.xihe.cp.policy.repository.GrantPresetRepository accessRoleRepository;

    @Autowired
    com.cc01cc.p.xihe.cp.policy.repository.GrantPresetBindingRepository bindingRepository;

    @Autowired
    PresetGrantMaterializer materializer;

    @Autowired
    AuthzContext authzContext;

    @Autowired
    JdbcTemplate jdbcTemplate;

    @Autowired
    AgentRunTokenService agentRunTokens;

    String userId;

    String prefixSessionId;

    UUID workspaceId;

    UUID unjoinedWorkspaceId;

    UUID principalId;

    UUID actingOwnerBId;

    UUID parentRunId;

    final List<UUID> sessionIds = new ArrayList<>();

    final List<UUID> chatRunIds = new ArrayList<>();

    final List<UUID> grantIds = new ArrayList<>();

    final List<WorkspaceAgentId> workspaceAgentIds = new ArrayList<>();

    final List<UUID> templateIds = new ArrayList<>();

    final List<UUID> presetIds = new ArrayList<>();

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

    void grantInstanceAdmin(UUID userId) {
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

    UUID createTablePreset(String scope, UUID scopeId, UUID presetId, String name,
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

    UUID createTableTemplate(UUID templateId, String scope, UUID scopeId, String name,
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

    Session saveAgentSession(UUID wsId, String ownerId, String title, ArrayNode cap) {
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

    ChatRun saveActingRun(Session session, UUID actingUserId) {
        UUID runId = UUID.randomUUID();
        ChatRun run = new ChatRun(runId.toString(), session.getId().toString(),
                actingUserId.toString(), workspaceId.toString(), "acting-" + runId,
                "a".repeat(64), "provider", "model", "workspace", "running");
        run.setAgentPrincipalId(principalId);
        ChatRun saved = chatRunRepository.saveAndFlush(run);
        chatRunIds.add(saved.getId());
        return saved;
    }

    Session saveDerivedSession(UUID wsId, String ownerId, Session parent, ChatRun parentRun,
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

    void bindPrincipal(UUID workspace, ArrayNode cap) {
        WorkspaceAgent binding = workspaceAgentRepository.saveAndFlush(
                new WorkspaceAgent(principalId.toString(), workspace.toString(), cap));
        workspaceAgentIds.add(binding.getId());
    }

    void setBindingCap(UUID workspace, ArrayNode cap) {
        WorkspaceAgent binding = workspaceAgentRepository.findById(
                new WorkspaceAgentId(principalId, workspace)).orElseThrow();
        binding.setPermissionsSnapshot(cap);
        workspaceAgentRepository.saveAndFlush(binding);
    }

    void seedPrefixFixture() {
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

    boolean readFileAllowed(String path, String sessionId) {
        String body = "{\"params\":{\"arguments\":{\"path\":\"" + path.replace("\\", "\\\\")
                + "\"}}}";
        return policyEngine.allowsByGrant(PolicyContext.EMPTY, "read_file", body, sessionId, userId,
                workspaceId.toString(), false);
    }

    UUID addGrant(String subjectType, UUID subjectId, String source,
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

    ArrayNode atoms(String... actionClasses) {
        ArrayNode permissions = objectMapper.createArrayNode();
        for (String actionClass : actionClasses) {
            ObjectNode atom = objectMapper.createObjectNode();
            atom.put("actionClass", actionClass);
            permissions.add(atom);
        }
        return permissions;
    }

    ArrayNode atomWithResource(String actionClass, String resource) {
        ArrayNode permissions = objectMapper.createArrayNode();
        ObjectNode atom = objectMapper.createObjectNode();
        atom.put("actionClass", actionClass);
        atom.put("resource", resource);
        permissions.add(atom);
        return permissions;
    }

    static PolicyRequest request(UUID wsId, String ownerId, Session session,
                                         String actionClass, String resource) {
        return new PolicyRequest("write_file", List.of(actionClass), List.of(resource), ToolShape.STRUCTURED,
                ownerId, wsId.toString(), session.getId().toString(), null, null);
    }
}
