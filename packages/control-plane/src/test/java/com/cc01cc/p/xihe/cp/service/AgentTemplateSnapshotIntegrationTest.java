package com.cc01cc.p.xihe.cp.service;

import org.springframework.jdbc.core.JdbcTemplate;

import com.cc01cc.p.xihe.cp.support.TestWorkspaceCleanup;

import com.cc01cc.p.xihe.cp.integration.WorkspaceFixture;

import com.cc01cc.p.xihe.cp.AbstractReusableIntegrationTest;
import com.cc01cc.p.xihe.cp.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.entity.AgentTemplate;
import com.cc01cc.p.xihe.cp.entity.AgentTemplatePreset;
import com.cc01cc.p.xihe.cp.entity.AuditLog;
import com.cc01cc.p.xihe.cp.entity.AuthorizationGrant;
import com.cc01cc.p.xihe.cp.entity.ConfigEntity;
import com.cc01cc.p.xihe.cp.entity.Session;
import com.cc01cc.p.xihe.cp.entity.GrantPreset;
import com.cc01cc.p.xihe.cp.entity.GrantPresetBinding;
import com.cc01cc.p.xihe.cp.entity.User;
import com.cc01cc.p.xihe.cp.entity.Workspace;
import com.cc01cc.p.xihe.cp.entity.WorkspaceRole;
import com.cc01cc.p.xihe.cp.integration.TestDataFactory;
import com.cc01cc.p.xihe.cp.policy.GrantPrincipalPathResolver;
import com.cc01cc.p.xihe.cp.policy.GrantSources;
import com.cc01cc.p.xihe.cp.policy.ToolFaceRegistry;
import com.cc01cc.p.xihe.cp.repository.AgentPrincipalRepository;
import com.cc01cc.p.xihe.cp.repository.AgentTemplatePresetRepository;
import com.cc01cc.p.xihe.cp.repository.AgentTemplateRepository;
import com.cc01cc.p.xihe.cp.repository.AuditLogRepository;
import com.cc01cc.p.xihe.cp.repository.AuthorizationGrantRepository;
import com.cc01cc.p.xihe.cp.repository.ConfigAuditRepository;
import com.cc01cc.p.xihe.cp.repository.ConfigJpaRepository;
import com.cc01cc.p.xihe.cp.repository.SessionRepository;
import com.cc01cc.p.xihe.cp.repository.UserRepository;
import com.cc01cc.p.xihe.cp.policy.AccessScope;
import com.cc01cc.p.xihe.cp.policy.PresetGrantMaterializer;
import com.cc01cc.p.xihe.cp.policy.SystemGrantPresetCatalog;
import com.cc01cc.p.xihe.cp.repository.GrantPresetBindingRepository;
import com.cc01cc.p.xihe.cp.repository.GrantPresetRepository;
import com.cc01cc.p.xihe.cp.repository.WorkspaceRepository;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AgentTemplateSnapshotIntegrationTest extends AbstractReusableIntegrationTest {

    @Autowired
    private JdbcTemplate jdbcTemplate;

    private static final String INSTANCE_PROMPT = "decoy-instance-layer-prompt-0374";
    private static final String WORKSPACE_PROMPT = "decoy-workspace-layer-prompt-0374";
    private static final String USER_PROMPT = "user-layer-prompt-0374";
    private static final String OUTSIDER_PROMPT = "outsider-user-layer-prompt-0374";
    private static final String SNAPSHOT_PROMPT_V2 = "user-layer-prompt-0374-v2";
    private static final Pattern SECRET_KEY = Pattern.compile("(?i)(secret|token|api[-_]?key|password)");
    private static final List<String> SNAPSHOT_FIELDS = List.of(
            "templateId", "templateName", "presetId", "presetName", "systemPrompt",
            "toolMode", "provider", "model", "permissions");

    @Autowired private AgentTemplateService agentTemplateService;
    @Autowired private AgentPrincipalService agentPrincipalService;
    @Autowired private AgentPrincipalRepository agentPrincipalRepository;
    @Autowired private AgentTemplateRepository agentTemplateRepository;
    @Autowired private AgentTemplatePresetRepository agentTemplatePresetRepository;
    @Autowired private UserRepository userRepository;
    @Autowired private WorkspaceRepository workspaceRepository;

    @Autowired private GrantPresetRepository accessRoleRepository;

    @Autowired private GrantPresetBindingRepository bindingRepository;

    @Autowired private PresetGrantMaterializer materializer;
    @Autowired private com.cc01cc.p.xihe.cp.policy.GrantDefaultService grantDefaultService;
    @Autowired private WorkspaceFixture workspaceFixture;
    @Autowired private ConfigJpaRepository configJpaRepository;
    @Autowired private AuthorizationGrantRepository grantRepository;
    @Autowired private AuditLogRepository auditLogRepository;
    @Autowired private ConfigAuditRepository configAuditRepository;
    @Autowired private SessionRepository sessionRepository;
    @Autowired private ObjectMapper objectMapper;

    private UUID memberUserId;
    private UUID adminUserId;
    private UUID outsiderUserId;
    private UUID workspaceId;
    private UUID memberTemplateId;
    private UUID memberRoleId;
    private UUID outsiderTemplateId;
    private UUID instanceTemplateId;
    private UUID workspaceTemplateId;
    private UUID memberPresetRowId;
    private UUID memberTemplateTableRowId;
    private UUID instancePresetRowId;
    private UUID instanceTemplateTableRowId;
    private UUID outsiderPresetRowId;
    private UUID outsiderTemplateTableRowId;
    private UUID workspacePresetRowId;
    private UUID workspaceTemplateTableRowId;
    private final List<UUID> configIds = new ArrayList<>();
    private final List<UUID> principalIds = new ArrayList<>();
    private final List<UUID> sessionIds = new ArrayList<>();

    @AfterEach
    void cleanFixtures() {
        for (UUID templateRowId : new UUID[] {
                memberTemplateTableRowId, instanceTemplateTableRowId,
                outsiderTemplateTableRowId, workspaceTemplateTableRowId}) {
            if (templateRowId != null) {
                agentTemplateRepository.deleteById(templateRowId);
            }
        }
        for (UUID presetRowId : new UUID[] {
                memberPresetRowId, instancePresetRowId,
                outsiderPresetRowId, workspacePresetRowId}) {
            if (presetRowId != null) {
                agentTemplatePresetRepository.deleteById(presetRowId);
            }
        }
        configIds.forEach(configId -> configAuditRepository.deleteAll(
                configAuditRepository.findByConfigIdOrderByChangedAtDesc(configId.toString())));
        configJpaRepository.deleteAllById(configIds);
        sessionIds.forEach(sessionRepository::deleteById);
        principalIds.forEach(principalId -> {
            grantRepository.deleteAll(grantRepository.findBySubjectTypeAndSubjectId(
                    GrantPrincipalPathResolver.AGENT_PRINCIPAL, principalId));
            agentPrincipalRepository.deleteById(principalId);
        });
        for (UUID userId : new UUID[] {memberUserId, adminUserId, outsiderUserId}) {
            if (userId != null) {
                grantRepository.deleteAll(grantRepository.findBySubjectTypeAndSubjectId(
                        GrantPrincipalPathResolver.USER, userId));
                auditLogRepository.deleteAll(auditLogRepository.findByUserIdOrderByCreatedAtDesc(userId.toString()));
            }
        }
        if (workspaceId != null) {
            workspaceFixture.unbindWorkspace(workspaceId);
            TestWorkspaceCleanup.deleteWorkspace(jdbcTemplate, workspaceId);
        }
        if (adminUserId != null) {
            userRepository.deleteById(adminUserId);
        }
        if (outsiderUserId != null) {
            userRepository.deleteById(outsiderUserId);
        }
        if (memberUserId != null) {
            userRepository.deleteById(memberUserId);
        }
    }

    @Test
    void instanceUserWorkspaceLayerReadsEnforceFailClosedBoundaries() {
        fixture();
        String memberGlobal = TestDataFactory.createGlobalToken(
                memberUserId.toString(), memberEmail(), "USER", 0);
        String memberWorkspace = TestDataFactory.createWorkspaceToken(
                memberUserId.toString(), memberEmail(), "USER", workspaceId.toString(), 0);
        String adminGlobal = TestDataFactory.createGlobalToken(
                adminUserId.toString(), adminEmail(), "ADMIN", 0);
        String outsiderGlobal = TestDataFactory.createGlobalToken(
                outsiderUserId.toString(), outsiderEmail(), "USER", 0);

        ResponseEntity<Map> mergedConfig = restClient.exchange(
                url("/api/v1/config/agent-config"), HttpMethod.GET,
                new HttpEntity<>(bearerHeaders(memberGlobal)), Map.class);
        assertEquals(HttpStatus.OK, mergedConfig.getStatusCode(),
                "agent-config stays a merged runtime-key view; only the retired template keys are gone");
        assertFalse(mergedConfig.getBody().containsKey("presets"));
        assertFalse(mergedConfig.getBody().containsKey("templates"));

        ResponseEntity<String> instanceDenied = get("?layer=instance", memberGlobal);
        assertEquals(HttpStatus.FORBIDDEN, instanceDenied.getStatusCode());
        assertEquals("FORBIDDEN", problemCode(instanceDenied.getBody()));
        assertNoTemplateContent(instanceDenied.getBody());
        assertNoSecretKeys(instanceDenied.getBody());

        ResponseEntity<String> instanceOk = get("?layer=instance", adminGlobal);
        assertEquals(HttpStatus.OK, instanceOk.getStatusCode());
        assertEquals("instance", readTree(instanceOk.getBody()).path("layer").asText());
        assertTrue(readTree(instanceOk.getBody()).path("templates").size() >= 1,
                "the instance table list includes the fixture plus the seeded guard templates");
        assertTrue(instanceOk.getBody().contains(instanceTemplateId.toString()));
        assertTrue(instanceOk.getBody().contains(INSTANCE_PROMPT));
        assertFalse(instanceOk.getBody().contains(USER_PROMPT));
        assertFalse(instanceOk.getBody().contains(WORKSPACE_PROMPT));
        assertNoSecretKeys(instanceOk.getBody());

        ResponseEntity<String> userOk = get("?layer=user", memberGlobal);
        assertEquals(HttpStatus.OK, userOk.getStatusCode());
        JsonNode userBody = readTree(userOk.getBody());
        assertEquals("user", userBody.path("layer").asText());
        assertTrue(userBody.has("workspaceId"));
        assertTrue(userBody.path("workspaceId").isNull(),
                "user layer has no workspace scope; workspaceId is not a generic scope id");
        assertEquals(1, userBody.path("templates").size());
        assertEquals(memberTemplateId.toString(),
                userBody.path("templates").get(0).path("id").asText());
        for (String field : List.of("id", "name", "description", "systemPrompt", "toolMode",
                "provider", "model", "presetId")) {
            assertTrue(userBody.path("templates").get(0).has(field),
                    "template list row must keep field " + field);
        }
        assertTrue(userOk.getBody().contains(USER_PROMPT));
        assertFalse(userOk.getBody().contains(OUTSIDER_PROMPT),
                "user layer reads must not cross into another user's layer");
        assertFalse(userOk.getBody().contains(INSTANCE_PROMPT),
                "user layer reads must not fall back to the instance layer");
        assertFalse(userOk.getBody().contains(WORKSPACE_PROMPT),
                "user layer reads must not merge the workspace layer");
        assertNoSecretKeys(userOk.getBody());

        ResponseEntity<String> workspaceParam = get(
                "?layer=workspace&workspaceId=" + workspaceId, memberGlobal);
        assertEquals(HttpStatus.OK, workspaceParam.getStatusCode(), workspaceParam.getBody());
        JsonNode workspaceBody = readTree(workspaceParam.getBody());
        assertEquals("workspace", workspaceBody.path("layer").asText());
        assertEquals(workspaceId.toString(), workspaceBody.path("workspaceId").asText());
        assertEquals(1, workspaceBody.path("templates").size());
        assertEquals(workspaceTemplateId.toString(),
                workspaceBody.path("templates").get(0).path("id").asText());
        assertTrue(workspaceParam.getBody().contains(WORKSPACE_PROMPT));
        assertFalse(workspaceParam.getBody().contains(USER_PROMPT));
        assertFalse(workspaceParam.getBody().contains(INSTANCE_PROMPT));
        assertNoSecretKeys(workspaceParam.getBody());

        ResponseEntity<String> workspaceFallback = get("?layer=workspace", memberWorkspace);
        assertEquals(HttpStatus.OK, workspaceFallback.getStatusCode());
        assertEquals(workspaceId.toString(),
                readTree(workspaceFallback.getBody()).path("workspaceId").asText(),
                "missing workspaceId falls back to the tenant workspace context");
        assertNoSecretKeys(workspaceFallback.getBody());

        ResponseEntity<String> nonMember = get(
                "?layer=workspace&workspaceId=" + workspaceId, outsiderGlobal);
        assertEquals(HttpStatus.FORBIDDEN, nonMember.getStatusCode());
        assertEquals("WORKSPACE_FORBIDDEN", problemCode(nonMember.getBody()));
        assertNoTemplateContent(nonMember.getBody());
        assertNoSecretKeys(nonMember.getBody());

        ResponseEntity<String> missingWorkspace = get(
                "?layer=workspace&workspaceId=" + UUID.randomUUID(), memberGlobal);
        assertEquals(HttpStatus.FORBIDDEN, missingWorkspace.getStatusCode());
        assertEquals("WORKSPACE_FORBIDDEN", problemCode(missingWorkspace.getBody()));
        assertNoSecretKeys(missingWorkspace.getBody());

        ResponseEntity<String> missingLayer = get("", memberGlobal);
        assertEquals(HttpStatus.BAD_REQUEST, missingLayer.getStatusCode());
        assertEquals("INVALID_REQUEST", problemCode(missingLayer.getBody()));

        ResponseEntity<String> invalidLayer = get("?layer=merged", memberGlobal);
        assertEquals(HttpStatus.BAD_REQUEST, invalidLayer.getStatusCode());
        assertEquals("INVALID_REQUEST", problemCode(invalidLayer.getBody()));

        ResponseEntity<String> noWorkspaceContext = get("?layer=workspace", memberGlobal);
        assertEquals(HttpStatus.OK, noWorkspaceContext.getStatusCode());

        ResponseEntity<String> malformedWorkspaceId = get(
                "?layer=workspace&workspaceId=not-a-uuid", memberGlobal);
        assertEquals(HttpStatus.BAD_REQUEST, malformedWorkspaceId.getStatusCode());
        assertEquals("INVALID_REQUEST", problemCode(malformedWorkspaceId.getBody()));
    }

    @Test
    void tableTemplateRoutesKeepLayerIsolationAndConfigHasNoTemplateKeys() {
        fixture();
        String memberGlobal = TestDataFactory.createGlobalToken(
                memberUserId.toString(), memberEmail(), "USER", 0);
        String adminGlobal = TestDataFactory.createGlobalToken(
                adminUserId.toString(), adminEmail(), "ADMIN", 0);

        ResponseEntity<String> instanceDenied = getConfigLayer("instance", null, memberGlobal);
        assertEquals(HttpStatus.FORBIDDEN, instanceDenied.getStatusCode());
        assertEquals("FORBIDDEN", problemCode(instanceDenied.getBody()));
        assertFalse(instanceDenied.getBody().contains(INSTANCE_PROMPT));

        ResponseEntity<String> instanceAdmin = getConfigLayer("instance", null, adminGlobal);
        assertEquals(HttpStatus.OK, instanceAdmin.getStatusCode());
        assertFalse(instanceAdmin.getBody().contains(INSTANCE_PROMPT),
                "template content lives in the table, not in the config document");

        ResponseEntity<String> userLayer = getConfigLayer("user", null, memberGlobal);
        assertEquals(HttpStatus.OK, userLayer.getStatusCode());
        assertFalse(userLayer.getBody().contains(USER_PROMPT));
        assertFalse(userLayer.getBody().contains(INSTANCE_PROMPT));

        ResponseEntity<String> workspaceLayer = getConfigLayer("workspace", workspaceId, memberGlobal);
        assertEquals(HttpStatus.OK, workspaceLayer.getStatusCode(), workspaceLayer.getBody());
        assertFalse(workspaceLayer.getBody().contains(WORKSPACE_PROMPT));
        assertFalse(workspaceLayer.getBody().contains(INSTANCE_PROMPT));

        ResponseEntity<String> userTemplates = get("?layer=user", memberGlobal);
        assertEquals(HttpStatus.OK, userTemplates.getStatusCode(), userTemplates.getBody());
        assertTrue(userTemplates.getBody().contains(USER_PROMPT));
        assertFalse(userTemplates.getBody().contains(INSTANCE_PROMPT));
        assertFalse(userTemplates.getBody().contains(WORKSPACE_PROMPT));
        assertFalse(userTemplates.getBody().contains(OUTSIDER_PROMPT));

        ResponseEntity<String> instanceTemplates = get("?layer=instance", adminGlobal);
        assertEquals(HttpStatus.OK, instanceTemplates.getStatusCode(), instanceTemplates.getBody());
        assertTrue(instanceTemplates.getBody().contains(INSTANCE_PROMPT));
        assertFalse(instanceTemplates.getBody().contains(USER_PROMPT));

        ResponseEntity<String> workspaceTemplates = get(
                "?layer=workspace&workspaceId=" + workspaceId, memberGlobal);
        assertEquals(HttpStatus.OK, workspaceTemplates.getStatusCode(), workspaceTemplates.getBody());
        assertTrue(workspaceTemplates.getBody().contains(WORKSPACE_PROMPT));
        assertFalse(workspaceTemplates.getBody().contains(INSTANCE_PROMPT));
        assertFalse(workspaceTemplates.getBody().contains(USER_PROMPT));
    }

    @Test
    void crossLayerEnumerationIsDeniedWith403ProblemBodies() {
        fixture();
        String outsiderGlobal = TestDataFactory.createGlobalToken(
                outsiderUserId.toString(), outsiderEmail(), "USER", 0);
        String memberGlobal = TestDataFactory.createGlobalToken(
                memberUserId.toString(), memberEmail(), "USER", 0);

        ResponseEntity<String> instanceEnum = get("?layer=instance", outsiderGlobal);
        assertEquals(HttpStatus.FORBIDDEN, instanceEnum.getStatusCode());
        assertNoTemplateContent(instanceEnum.getBody());
        assertNoSecretKeys(instanceEnum.getBody());
        assertFalse(instanceEnum.getBody().contains(instanceTemplateId.toString()));

        ResponseEntity<String> workspaceEnum = get(
                "?layer=workspace&workspaceId=" + workspaceId, outsiderGlobal);
        assertEquals(HttpStatus.FORBIDDEN, workspaceEnum.getStatusCode());
        assertNoTemplateContent(workspaceEnum.getBody());
        assertNoSecretKeys(workspaceEnum.getBody());
        assertFalse(workspaceEnum.getBody().contains(workspaceTemplateId.toString()));

        ResponseEntity<String> memberUserLayer = get("?layer=user", memberGlobal);
        assertEquals(HttpStatus.OK, memberUserLayer.getStatusCode());
        assertFalse(memberUserLayer.getBody().contains(instanceTemplateId.toString()),
                "the user layer response must not carry instance template IDs");
        assertFalse(memberUserLayer.getBody().contains(workspaceTemplateId.toString()),
                "the user layer response must not carry workspace template IDs");
        assertFalse(memberUserLayer.getBody().contains(outsiderTemplateId.toString()),
                "the user layer response must not carry another user's template IDs");
    }

    @Test
    void templateSnapshotFreezesAtPrincipalCreationAndSurvivesConfigEdits() {
        fixture();
        AgentTemplateService.ResolvedTemplate resolved = agentTemplateService.resolveForCreation(
                memberUserId.toString(), workspaceId.toString(), memberTemplateId.toString());
        assertEquals("user", resolved.sourceLayer());

        AgentPrincipal first = agentPrincipalService.createPrincipal(
                memberUserId.toString(), "SnapshotPrincipalA",
                memberTemplateId.toString(), resolved.snapshot());
        principalIds.add(first.getId());
        AgentPrincipal second = agentPrincipalService.createPrincipal(
                memberUserId.toString(), "SnapshotPrincipalB",
                memberTemplateId.toString(), resolved.snapshot());
        principalIds.add(second.getId());

        JsonNode firstSnapshot = agentPrincipalRepository.findById(first.getId()).orElseThrow()
                .getTemplateSnapshot();
        JsonNode secondSnapshot = agentPrincipalRepository.findById(second.getId()).orElseThrow()
                .getTemplateSnapshot();
        for (String field : SNAPSHOT_FIELDS) {
            assertTrue(firstSnapshot.has(field), "snapshot must carry " + field);
            assertEquals(firstSnapshot.get(field), secondSnapshot.get(field),
                    "both principals must freeze the same " + field);
        }
        assertSnapshotFields(firstSnapshot, USER_PROMPT);
        assertSnapshotFields(secondSnapshot, USER_PROMPT);

        Session firstSession = saveAgentSession(first);
        Session secondSession = saveAgentSession(second);

        AgentTemplate templatesRow = agentTemplateRepository.findById(memberTemplateTableRowId)
                .orElseThrow();
        templatesRow.setSystemPrompt(SNAPSHOT_PROMPT_V2);
        agentTemplateRepository.saveAndFlush(templatesRow);
        AgentTemplatePreset rolesRow = agentTemplatePresetRepository.findById(memberPresetRowId)
                .orElseThrow();
        rolesRow.setPermissions(atoms("read"));
        agentTemplatePresetRepository.saveAndFlush(rolesRow);

        AgentTemplateService.ResolvedTemplate reloaded = agentTemplateService.resolveForCreation(
                memberUserId.toString(), workspaceId.toString(), memberTemplateId.toString());
        assertEquals(SNAPSHOT_PROMPT_V2, reloaded.snapshot().path("systemPrompt").asText(),
                "control assertion: the table edit is visible to new resolutions");
        assertEquals(atoms("read"), reloaded.snapshot().path("permissions"),
                "control assertion: the preset edit is visible to new resolutions");

        JsonNode firstAfter = agentPrincipalRepository.findById(first.getId()).orElseThrow()
                .getTemplateSnapshot();
        JsonNode secondAfter = agentPrincipalRepository.findById(second.getId()).orElseThrow()
                .getTemplateSnapshot();
        for (String field : SNAPSHOT_FIELDS) {
            assertEquals(firstSnapshot.get(field), firstAfter.get(field),
                    "existing principal A snapshot must not follow the " + field + " config edit");
            assertEquals(firstSnapshot.get(field), secondAfter.get(field),
                    "existing principal B snapshot must not follow the " + field + " config edit");
        }
        assertSnapshotFields(firstAfter, USER_PROMPT);
        assertSnapshotFields(secondAfter, USER_PROMPT);

        // task-1373: sessions.agent_permissions_snapshot is gone, so "the session cap is frozen at
        // creation" no longer exists to assert — the cap now follows the principal's live binding.
        assertNotNull(sessionRepository.findById(firstSession.getId()).orElseThrow());
        assertNotNull(sessionRepository.findById(secondSession.getId()).orElseThrow());
    }

    @Test
    void templateCrudRequiresScopeGrantsAndWritesAudit() throws Exception {
        fixture();
        addUserGrant(adminUserId, ToolFaceRegistry.ACTION_CREATE_TEMPLATE, "*");
        addUserGrant(adminUserId, "read", "*");
        addUserGrant(memberUserId, ToolFaceRegistry.ACTION_CREATE_TEMPLATE, "*");
        addUserGrant(memberUserId, "read", "*");
        addUserGrant(memberUserId, "write", "*");

        String adminToken = TestDataFactory.createGlobalToken(adminUserId.toString(), adminEmail(), "ADMIN", 0);
        String memberToken = TestDataFactory.createGlobalToken(memberUserId.toString(), memberEmail(), "USER", 0);

        UUID instanceRoleId = UUID.randomUUID();
        UUID instanceWriteTemplateId = UUID.randomUUID();
        createTablePreset(AgentTemplate.SCOPE_INSTANCE, null, instanceRoleId, "New instance role");
        ResponseEntity<Map> instanceWrite = postTemplate(adminToken, Map.of(
                "scope", "instance",
                "name", "New instance template",
                "description", "instance template",
                "systemPrompt", "instance-write-prompt",
                "toolMode", "workspace",
                "presetId", instanceRoleId.toString(),
                "defaultGrants", List.of(Map.of("actionClass", "read"))));
        assertEquals(HttpStatus.CREATED, instanceWrite.getStatusCode(), String.valueOf(instanceWrite.getBody()));
        instanceWriteTemplateId = UUID.fromString((String) instanceWrite.getBody().get("id"));

        UUID userRoleId = UUID.randomUUID();
        createTablePreset(AgentTemplate.SCOPE_USER, memberUserId, userRoleId, "New user role");
        ResponseEntity<Map> userWrite = postTemplate(memberToken, Map.of(
                "scope", "user",
                "scopeId", memberUserId.toString(),
                "name", "New user template",
                "systemPrompt", "user-write-prompt",
                "toolMode", "workspace",
                "presetId", userRoleId.toString(),
                "defaultGrants", List.of(Map.of("actionClass", "read"))));
        assertEquals(HttpStatus.CREATED, userWrite.getStatusCode(), String.valueOf(userWrite.getBody()));

        UUID workspaceRoleId = UUID.randomUUID();
        createTablePreset(AgentTemplate.SCOPE_WORKSPACE, workspaceId, workspaceRoleId, "New workspace role");
        ResponseEntity<Map> workspaceDenied = postTemplate(memberToken, Map.of(
                "scope", "workspace",
                "scopeId", workspaceId.toString(),
                "name", "New workspace template",
                "systemPrompt", "workspace-write-prompt",
                "toolMode", "workspace",
                "presetId", workspaceRoleId.toString(),
                "defaultGrants", List.of(Map.of("actionClass", "read"))));
        assertEquals(HttpStatus.FORBIDDEN, workspaceDenied.getStatusCode(),
                "CREATE_TEMPLATE alone must not replace Workspace management permission");

        addUserGrant(memberUserId, ToolFaceRegistry.ACTION_MANAGE_WORKSPACE_AGENTS, workspaceId.toString());
        ResponseEntity<Map> workspaceWrite = postTemplate(memberToken, Map.of(
                "scope", "workspace",
                "scopeId", workspaceId.toString(),
                "name", "New workspace template",
                "systemPrompt", "workspace-write-prompt",
                "toolMode", "workspace",
                "presetId", workspaceRoleId.toString(),
                "defaultGrants", List.of(Map.of("actionClass", "read"))));
        assertEquals(HttpStatus.CREATED, workspaceWrite.getStatusCode(), String.valueOf(workspaceWrite.getBody()));

        JsonNode instanceCreated = createdTemplateAudit(adminUserId,
                UUID.fromString((String) instanceWrite.getBody().get("id")));
        JsonNode userCreated = createdTemplateAudit(memberUserId,
                UUID.fromString((String) userWrite.getBody().get("id")));
        JsonNode workspaceCreated = createdTemplateAudit(memberUserId,
                UUID.fromString((String) workspaceWrite.getBody().get("id")));
        assertEquals(workspaceId.toString(), workspaceCreated.path("workspaceId").asText());
        for (JsonNode audit : List.of(instanceCreated, userCreated, workspaceCreated)) {
            assertEquals(ToolFaceRegistry.ACTION_CREATE_TEMPLATE,
                    audit.path("details").path("authorizationAction").asText());
            assertTrue(audit.path("details").has("scope"));
        }

        ResponseEntity<Map> legacyWrite = putConfig("instance", null, null, Map.of(
                "templates", templateConfig(instanceWriteTemplateId, "New instance template",
                        instanceRoleId, "instance-write-prompt").toString()), adminToken);
        assertEquals(HttpStatus.GONE, legacyWrite.getStatusCode(), String.valueOf(legacyWrite.getBody()));
        assertEquals("AGENT_TEMPLATE_CONFIG_RETIRED", legacyWrite.getBody().get("code"));
        assertTrue(configJpaRepository.findByLayerAndDomainAndConfigKey(
                "instance", "agent-config", "templates").isEmpty(),
                "a retired write must not leave a config row");
    }

    @Test
    void templateWriteRejectsPermissionExpansionAndImportWithoutGrantIsAtomic() throws Exception {
        fixture();
        addUserGrant(outsiderUserId, ToolFaceRegistry.ACTION_CREATE_TEMPLATE, "*");
        addUserGrant(outsiderUserId, "read", "*");
        String outsiderToken = TestDataFactory.createGlobalToken(outsiderUserId.toString(), outsiderEmail(), "USER", 0);

        int outsiderRowsBefore = configJpaRepository.findByUserIdAndDomain(outsiderUserId, "agent-config").size();
        UUID roleId = UUID.randomUUID();
        UUID templateId = UUID.randomUUID();
        ResponseEntity<Map> overGrant = putConfig("user", null, null, Map.of(
                "presets", roleConfig(roleId, "Too powerful role", atoms("read", "write")).toString(),
                "templates", templateConfig(templateId, "Over-granted template", roleId,
                        "must-not-persist-prompt").toString()), outsiderToken);
        assertEquals(HttpStatus.GONE, overGrant.getStatusCode(),
                "the retired config write face no longer carries create authority: "
                        + overGrant.getBody());
        assertEquals("AGENT_TEMPLATE_CONFIG_RETIRED", overGrant.getBody().get("code"));
        assertEquals(outsiderRowsBefore,
                configJpaRepository.findByUserIdAndDomain(outsiderUserId, "agent-config").size());
        assertTrue(auditLogRepository.findByUserIdOrderByCreatedAtDesc(outsiderUserId.toString()).stream()
                .noneMatch(audit -> audit.getAction().startsWith("agent_template_")));

        String adminToken = TestDataFactory.createGlobalToken(adminUserId.toString(), adminEmail(), "ADMIN", 0);
        Map<String, Object> importBody = Map.of(
                "logging", Map.of("levelCp", "WARN"),
                "agent-config", Map.of("presets", List.of(), "templates", List.of()));
        String jsonc = objectMapper.writeValueAsString(importBody);
        ResponseEntity<Map> importDenied = restClient.exchange(
                url("/api/v1/config/import"), HttpMethod.POST,
                new HttpEntity<>(jsonc, bearerHeaders(adminToken)), Map.class);
        assertEquals(HttpStatus.OK, importDenied.getStatusCode(), String.valueOf(importDenied.getBody()));
        assertEquals(2, importDenied.getBody().get("skipped"));
        assertTrue(String.valueOf(importDenied.getBody().get("warnings"))
                .contains("retired Agent-template key"));
        assertEquals(1, configJpaRepository.findByLayerAndDomain("instance", "logging").size(),
                "the file only imports the surviving non-template key");
    }

    /**
     * PLAN-0610 W4a (round-3 P1-4): the instance template layer is gated by the
     * {@code cap:instance:admin} capability, which comes from a role binding — the retired
     * {@code users.role} column no longer authorizes anything.
     */
    private void grantInstanceAdmin(UUID userId) {
        GrantPreset adminRole = accessRoleRepository.findByName(SystemGrantPresetCatalog.ADMIN)
                .orElseThrow();
        // One instance tier per subject: replace whatever binding exists (the fixture's accounts are
        // created directly, so this is normally empty) before materializing.
        bindingRepository.deleteAll(bindingRepository.findBySubjectTypeAndSubjectIdAndScopeType(
                "user", userId, AccessScope.INSTANCE));
        bindingRepository.flush();
        bindingRepository.save(new GrantPresetBinding(adminRole.getId(), "user", userId,
                AccessScope.INSTANCE, null, userId));
        materializer.materializeSubject("user", userId, userId, null);
    }

    private void fixture() {
        User member = userRepository.saveAndFlush(new User("tpl-snapshot-member-" + UUID.randomUUID() + "@test.com",
                "hash", "Template read member"));
        memberUserId = member.getId();
        // B 类根因（BL-326）：member 是这里创建 agent principal 的人，必须持有 instance USER 默认集，
        // 否则给新 agent 的默认 AGENT_USER 原子会触发 GrantabilityGuard（read/write/… 超出调用者持有）。
        // 单一来源：与 AuthService/UserAdminService 相同的 ensureUserDefault。
        grantDefaultService.ensureUserDefault(member);
        User admin = userRepository.saveAndFlush(new User("tpl-snapshot-admin-" + UUID.randomUUID() + "@test.com",
                "hash", "Template read admin"));
        adminUserId = admin.getId();
        grantInstanceAdmin(adminUserId);
        User outsider = userRepository.saveAndFlush(new User("tpl-snapshot-outsider-" + UUID.randomUUID() + "@test.com",
                "hash", "Template read outsider"));
        outsiderUserId = outsider.getId();

        Workspace workspace = workspaceRepository.saveAndFlush(
                TestDataFactory.directAttachWorkspace("Template read workspace"));
        workspaceId = workspace.getId();
        // PLAN-0610 W4b: the member is a plain EDITOR. WS_OWNER materializes
        // MANAGE_WORKSPACE_AGENTS/workspace:admin by design, which would mask the gate under test.
        workspaceFixture.bindWorkspaceRole(workspaceId.toString(), memberUserId.toString(), WorkspaceRole.EDITOR);

        // PLAN-0625 V97: the instance layer now ships builtin agent-config seeds
        // (the guard preset). This fixture predates them and assumes an empty instance
        // layer — make that assumption explicit instead of colliding on uq_config_instance_scope.
        for (ConfigEntity seeded : configJpaRepository.findByLayerAndDomain("instance", "agent-config")) {
            configJpaRepository.delete(seeded);
        }
        configJpaRepository.flush();

        UUID instanceRoleId = UUID.randomUUID();
        instanceTemplateId = UUID.randomUUID();
        instancePresetRowId = createTablePreset(
                AgentTemplate.SCOPE_INSTANCE, null, instanceRoleId, "Instance role");
        instanceTemplateTableRowId = createTableTemplate(
                instanceTemplateId, AgentTemplate.SCOPE_INSTANCE, null,
                "Instance template", instanceRoleId, INSTANCE_PROMPT);

        memberRoleId = UUID.randomUUID();
        memberTemplateId = UUID.randomUUID();
        memberPresetRowId = createTablePresetWithPermissions(
                AgentTemplate.SCOPE_USER, memberUserId, memberRoleId, "Template read role", "read", "write");
        memberTemplateTableRowId = createTableTemplate(
                memberTemplateId, AgentTemplate.SCOPE_USER, memberUserId,
                "Template read user", memberRoleId, USER_PROMPT);

        UUID outsiderRoleId = UUID.randomUUID();
        outsiderTemplateId = UUID.randomUUID();
        outsiderPresetRowId = createTablePreset(
                AgentTemplate.SCOPE_USER, outsiderUserId, outsiderRoleId, "Outsider role");
        outsiderTemplateTableRowId = createTableTemplate(
                outsiderTemplateId, AgentTemplate.SCOPE_USER, outsiderUserId,
                "Outsider template", outsiderRoleId, OUTSIDER_PROMPT);

        UUID workspaceRoleId = UUID.randomUUID();
        workspaceTemplateId = UUID.randomUUID();
        workspacePresetRowId = createTablePreset(
                AgentTemplate.SCOPE_WORKSPACE, workspaceId, workspaceRoleId, "Workspace role");
        workspaceTemplateTableRowId = createTableTemplate(
                workspaceTemplateId, AgentTemplate.SCOPE_WORKSPACE, workspaceId,
                "Workspace template", workspaceRoleId, WORKSPACE_PROMPT);
    }

    private ResponseEntity<Map> putConfig(String layer, UUID userId, UUID targetWorkspaceId,
                                          Map<String, String> body, String token) {
        String path = switch (layer) {
            case "instance" -> "/api/v1/config/instance/agent-config";
            case "user" -> "/api/v1/config/user/agent-config";
            case "workspace" -> "/api/v1/workspaces/" + targetWorkspaceId + "/config/agent-config";
            default -> throw new IllegalArgumentException("Unknown config layer: " + layer);
        };
        HttpHeaders headers = bearerHeaders(token);
        return restClient.exchange(url(path), HttpMethod.PUT, new HttpEntity<>(body, headers), Map.class);
    }

    private ResponseEntity<Map> postTemplate(String token, Map<String, Object> body) {
        HttpHeaders headers = bearerHeaders(token);
        headers.setContentType(org.springframework.http.MediaType.APPLICATION_JSON);
        return restClient.exchange(
                url("/api/v1/agent-templates"), HttpMethod.POST,
                new HttpEntity<>(body, headers), Map.class);
    }

    private UUID createTablePreset(String scope, UUID scopeId, UUID presetId, String name) {
        return createTablePresetWithPermissions(scope, scopeId, presetId, name, "read");
    }

    private UUID createTablePresetWithPermissions(String scope, UUID scopeId, UUID presetId,
                                                  String name, String... actionClasses) {
        AgentTemplatePreset preset = new AgentTemplatePreset();
        preset.setScope(scope);
        preset.setScopeId(scopeId);
        preset.setPresetId(presetId);
        preset.setName(name);
        preset.setPermissions(atoms(actionClasses));
        return agentTemplatePresetRepository.saveAndFlush(preset).getId();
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
        template.setToolMode(AgentTemplate.TOOL_MODE_WORKSPACE);
        template.setPresetId(presetId);
        template.setDefaultGrants(atoms("read"));
        template.setModelIntent(objectMapper.createObjectNode()
                .put("provider", "openai")
                .put("model", "test-model"));
        return agentTemplateRepository.saveAndFlush(template).getId();
    }

    private HttpHeaders bearerHeaders(String token) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(token);
        return headers;
    }

    /**
     * One hand-written {@code source='assigned'} atom for the subject. PLAN-0610 W4a / task-933:
     * the fixture's admin
     * now holds a real ADMIN binding whose materialization already writes the same atoms, and
     * {@code uq_grants_role_atom} is (subject, scope, atom) — so an atom that is already materialized is
     * left alone instead of failing with a duplicate key.
     */
    private void addUserGrant(UUID userId, String actionClass, String resource) throws Exception {
        boolean exists = grantRepository.findBySubjectTypeAndSubjectId("user", userId).stream()
                .filter(row -> GrantSources.ASSIGNED.equals(row.getSource()))
                .anyMatch(row -> {
                    var atom = row.getPermissions().get(0);
                    return actionClass.equals(atom.path("actionClass").asText())
                            && resource.equals(atom.path("resource").asText("*"));
                });
        if (exists) {
            return;
        }
        AuthorizationGrant grant = new AuthorizationGrant();
        grant.setId(UUID.randomUUID());
        grant.setGranterType(GrantPrincipalPathResolver.USER);
        grant.setGranterId(userId);
        grant.setSubjectType(GrantPrincipalPathResolver.USER);
        grant.setSubjectId(userId);
        grant.setSource(GrantSources.ASSIGNED);
        grant.setReadState("read");
        ObjectNode atom = objectMapper.createObjectNode();
        atom.put("actionClass", actionClass);
        atom.put("resource", resource);
        ArrayNode permissions = objectMapper.createArrayNode();
        permissions.add(atom);
        grant.setPermissions(permissions);
        grantRepository.saveAndFlush(grant);
    }

    private JsonNode createdTemplateAudit(UUID actorId, UUID templateId) {
        AuditLog audit = auditLogRepository.findByUserIdOrderByCreatedAtDesc(actorId.toString()).stream()
                .filter(entry -> "agent_template_created".equals(entry.getAction())
                        && templateId.toString().equals(entry.getResourceId()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("Missing agent_template_created audit for " + templateId));
        ObjectNode result = objectMapper.createObjectNode();
        result.put("userId", audit.getUserId());
        result.put("workspaceId", audit.getWorkspaceId());
        try {
            result.set("details", objectMapper.readTree(audit.getDetails()));
        } catch (Exception e) {
            throw new IllegalStateException("Audit details are not valid JSON", e);
        }
        return result;
    }

    private Session saveAgentSession(AgentPrincipal principal) {
        Session session = new Session(workspaceId.toString(), memberUserId.toString(),
                "Snapshot session " + principal.getName());
        session.setId(UUID.randomUUID());
        Session saved = sessionRepository.save(session);
        sessionIds.add(saved.getId());
        return saved;
    }

    private void assertSnapshotFields(JsonNode snapshot, String systemPrompt) {
        assertEquals(memberTemplateId.toString(), snapshot.path("templateId").asText());
        assertEquals("Template read user", snapshot.path("templateName").asText());
        assertEquals(memberRoleId.toString(), snapshot.path("presetId").asText());
        assertEquals("Template read role", snapshot.path("presetName").asText());
        assertEquals(systemPrompt, snapshot.path("systemPrompt").asText());
        assertEquals("workspace", snapshot.path("toolMode").asText());
        assertEquals("openai", snapshot.path("provider").asText());
        assertEquals("test-model", snapshot.path("model").asText());
        assertEquals(atoms("read", "write"), snapshot.path("permissions"));
    }

    private void assertNoTemplateContent(String body) {
        assertNotNull(body);
        for (String prompt : List.of(INSTANCE_PROMPT, WORKSPACE_PROMPT, USER_PROMPT, OUTSIDER_PROMPT)) {
            assertFalse(body.contains(prompt), "response leaked a systemPrompt: " + prompt);
        }
        assertFalse(readTree(body).has("templates"),
                "denied response must not expose a templates array");
        assertFalse(body.contains("systemPrompt"), "denied response must not expose systemPrompt");
    }

    private void assertNoSecretKeys(String body) {
        assertNotNull(body);
        List<String> hits = new ArrayList<>();
        collectSecretKeys("", readTree(body), hits);
        assertTrue(hits.isEmpty(), "secret-like response keys: " + hits);
    }

    private void collectSecretKeys(String prefix, JsonNode node, List<String> hits) {
        if (node.isObject()) {
            Iterator<Map.Entry<String, JsonNode>> fields = node.properties().iterator();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> field = fields.next();
                if (SECRET_KEY.matcher(field.getKey()).find()) {
                    hits.add(prefix + field.getKey());
                }
                collectSecretKeys(prefix + field.getKey() + ".", field.getValue(), hits);
            }
        } else if (node.isArray()) {
            for (int i = 0; i < node.size(); i++) {
                collectSecretKeys(prefix + i + ".", node.get(i), hits);
            }
        }
    }

    private JsonNode readTree(String body) {
        try {
            return objectMapper.readTree(body);
        } catch (Exception e) {
            throw new IllegalStateException("Response body is not valid JSON: " + body, e);
        }
    }

    private String problemCode(String body) {
        return readTree(body).path("code").asText();
    }

    private ResponseEntity<String> get(String query, String token) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(token);
        return restClient.exchange(url("/api/v1/agent-templates" + query),
                HttpMethod.GET, new HttpEntity<Void>(headers), String.class);
    }

    private ResponseEntity<String> getConfigLayer(String layer, UUID targetWorkspaceId, String token) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(token);
        String query = "?layer=" + layer;
        if (targetWorkspaceId != null) {
            query += "&workspaceId=" + targetWorkspaceId;
        }
        String path = "workspace".equals(layer) && targetWorkspaceId != null
                ? "/api/v1/workspaces/" + targetWorkspaceId + "/config/agent-config"
                : "/api/v1/config/agent-config" + query;
        return restClient.exchange(url(path),
                HttpMethod.GET, new HttpEntity<Void>(headers), String.class);
    }

    private String memberEmail() {
        return userRepository.findById(memberUserId).orElseThrow().getEmail();
    }

    private String adminEmail() {
        return userRepository.findById(adminUserId).orElseThrow().getEmail();
    }

    private String outsiderEmail() {
        return userRepository.findById(outsiderUserId).orElseThrow().getEmail();
    }

    private ArrayNode roleConfig(UUID id, String name, ArrayNode permissions) {
        ObjectNode role = objectMapper.createObjectNode();
        role.put("id", id.toString());
        role.put("name", name);
        role.set("permissions", permissions);
        ArrayNode result = objectMapper.createArrayNode();
        result.add(role);
        return result;
    }

    private ArrayNode templateConfig(UUID id, String name, UUID roleId, String systemPrompt) {
        ObjectNode template = objectMapper.createObjectNode();
        template.put("id", id.toString());
        template.put("name", name);
        template.put("description", name + " description");
        template.put("systemPrompt", systemPrompt);
        template.put("toolMode", "workspace");
        template.put("provider", "openai");
        template.put("model", "test-model");
        template.put("presetId", roleId.toString());
        ArrayNode result = objectMapper.createArrayNode();
        result.add(template);
        return result;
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
}
