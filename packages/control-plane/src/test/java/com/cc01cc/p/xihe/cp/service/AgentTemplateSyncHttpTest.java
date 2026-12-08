package com.cc01cc.p.xihe.cp.service;

import com.cc01cc.p.xihe.cp.AbstractReusableIntegrationTest;
import com.cc01cc.p.xihe.cp.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.entity.AgentTemplate;
import com.cc01cc.p.xihe.cp.entity.AgentTemplatePreset;
import com.cc01cc.p.xihe.cp.entity.ChatRun;
import com.cc01cc.p.xihe.cp.entity.Session;
import com.cc01cc.p.xihe.cp.entity.User;
import com.cc01cc.p.xihe.cp.entity.Workspace;
import com.cc01cc.p.xihe.cp.integration.TestDataFactory;
import com.cc01cc.p.xihe.cp.integration.WorkspaceFixture;
import com.cc01cc.p.xihe.cp.policy.GrantDefaultService;
import com.cc01cc.p.xihe.cp.policy.ToolFaceRegistry;
import com.cc01cc.p.xihe.cp.repository.AgentPrincipalRepository;
import com.cc01cc.p.xihe.cp.repository.AgentTemplatePresetRepository;
import com.cc01cc.p.xihe.cp.repository.AgentTemplateRepository;
import com.cc01cc.p.xihe.cp.repository.AuthorizationGrantRepository;
import com.cc01cc.p.xihe.cp.repository.ChatRunRepository;
import com.cc01cc.p.xihe.cp.repository.SessionRepository;
import com.cc01cc.p.xihe.cp.repository.UserRepository;
import com.cc01cc.p.xihe.cp.repository.WorkspaceRepository;
import com.cc01cc.p.xihe.cp.support.TestWorkspaceCleanup;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * task-1926: the explicit template-to-Agent sync contract against the real tables and HTTP stack.
 *
 * <p>The diff is read-only; apply requires the preview token; permissions are never copied from
 * the template; tool/skill/model widening is refused; a running ChatRun keeps its frozen snapshot.
 */
class AgentTemplateSyncHttpTest extends AbstractReusableIntegrationTest {

    @Autowired private UserRepository users;
    @Autowired private GrantDefaultService grantDefaults;
    @Autowired private AuthorizationGrantRepository grants;
    @Autowired private AgentTemplateRepository templates;
    @Autowired private AgentTemplatePresetRepository presets;
    @Autowired private AgentPrincipalRepository principals;
    @Autowired private ChatRunRepository chatRuns;
    @Autowired private SessionRepository sessions;
    @Autowired private WorkspaceRepository workspaces;
    @Autowired private WorkspaceFixture workspaceFixture;
    @Autowired private SessionService sessionService;
    @Autowired private ObjectMapper mapper;
    @Autowired private JdbcTemplate jdbc;

    private UUID ownerId;
    private UUID workspaceId;
    private UUID presetId;
    private UUID templateId;
    private String ownerToken;
    private final List<UUID> sessionIds = new ArrayList<>();
    private final List<UUID> runIds = new ArrayList<>();

    @BeforeEach
    void fixture() throws Exception {
        restClient.setRequestFactory(new JdkClientHttpRequestFactory());
        User owner = users.saveAndFlush(new User(
                "tpl-sync-" + UUID.randomUUID() + "@test.com", "hash", "Template sync owner"));
        ownerId = owner.getId();
        grantDefaults.ensureUserDefault(owner);
        addGrant(ToolFaceRegistry.ACTION_CREATE_TEMPLATE, "*");
        addGrant(ToolFaceRegistry.ACTION_CREATE_OWN_AGENT, "*");
        ownerToken = TestDataFactory.createGlobalToken(ownerId.toString(),
                "tpl-sync-" + UUID.randomUUID() + "@test.com", "USER", 0);

        Workspace workspace = workspaceFixture.createOwnedWorkspace(
                "tpl-sync-ws-" + UUID.randomUUID(), ownerId.toString());
        workspaceId = workspace.getId();
        presetId = UUID.randomUUID();
        savePreset(presetId,
                "[{\"actionClass\":\"read\",\"resource\":\"*\"},"
                        + "{\"actionClass\":\"write\",\"resource\":\"*\"}]");
        templateId = UUID.randomUUID();
        saveTemplate(templateId, "sync-template", "prompt-v1", "none");
    }

    @AfterEach
    void cleanup() {
        runIds.forEach(id -> chatRuns.findById(id).ifPresent(chatRuns::delete));
        sessionIds.forEach(id -> sessions.findById(id).ifPresent(sessions::delete));
        if (ownerId == null) {
            return;
        }
        for (AgentPrincipal principal : principals.findByAgentOwnerUserId(ownerId)) {
            grants.deleteAll(grants.findBySubjectTypeAndSubjectId(
                    "agent_principal", principal.getId()));
            principals.deleteById(principal.getId());
        }
        templates.deleteAll(templates.findByScopeAndScopeIdOrderByCreatedAtAsc(
                AgentTemplate.SCOPE_USER, ownerId));
        presets.deleteAll(presets.findByScopeAndScopeId(AgentTemplate.SCOPE_USER, ownerId));
        grants.deleteAll(grants.findBySubjectTypeAndSubjectId("user", ownerId));
        if (workspaceId != null) {
            workspaceFixture.unbindWorkspace(workspaceId);
            TestWorkspaceCleanup.deleteWorkspace(jdbc, workspaceId);
        }
        users.deleteById(ownerId);
    }

    @Test
    void previewIsReadOnlyAndApplyNeedsThePreviewToken() throws Exception {
        AgentPrincipal agent = createAgent("SyncAgent", templateId);
        ChatRun run = runningRun(agent);
        JsonNode runSnapshot = run.getContextTemplateSnapshot().deepCopy();
        int grantRows = grants.findBySubjectTypeAndSubjectId(
                "agent_principal", agent.getId()).size();

        ResponseEntity<Map> edited = patchTemplate(templateId, Map.of(
                "systemPrompt", "prompt-v2",
                "description", "v2",
                "modelIntent", Map.of("provider", "openai", "model", "gpt-2")));
        assertEquals(HttpStatus.OK, edited.getStatusCode(), String.valueOf(edited.getBody()));
        UUID nextTemplateId = UUID.fromString((String) edited.getBody().get("id"));
        assertNotEquals(templateId, nextTemplateId);

        ResponseEntity<Map> preview = syncDiff(nextTemplateId, agent.getId());
        assertEquals(HttpStatus.OK, preview.getStatusCode(), String.valueOf(preview.getBody()));
        assertEquals(Boolean.TRUE, preview.getBody().get("canApply"), String.valueOf(preview.getBody()));
        assertEquals(Boolean.TRUE, preview.getBody().get("touchesModel"));
        String token = (String) preview.getBody().get("confirmToken");
        assertNotNull(token);
        assertTrue(fields(preview).stream().anyMatch(field ->
                "systemPrompt".equals(field.get("field"))
                        && "prompt-v1".equals(String.valueOf(field.get("before")))
                        && "prompt-v2".equals(String.valueOf(field.get("after")))));

        AgentPrincipal unchanged = principals.findById(agent.getId()).orElseThrow();
        assertEquals("prompt-v1", unchanged.getTemplateSnapshot().path("systemPrompt").asText());
        assertEquals(templateId.toString(), unchanged.getTemplateId());

        ResponseEntity<Map> noToken = postSync(nextTemplateId, agent.getId(), null);
        assertEquals(HttpStatus.BAD_REQUEST, noToken.getStatusCode(), String.valueOf(noToken.getBody()));
        assertEquals("AGENT_TEMPLATE_SYNC_CONFIRMATION_REQUIRED", noToken.getBody().get("code"));

        ResponseEntity<Map> applied = postSync(nextTemplateId, agent.getId(), token);
        assertEquals(HttpStatus.OK, applied.getStatusCode(), String.valueOf(applied.getBody()));
        assertTrue(((List<?>) applied.getBody().get("appliedFields")).contains("systemPrompt"));

        AgentPrincipal updated = principals.findById(agent.getId()).orElseThrow();
        assertEquals("prompt-v2", updated.getTemplateSnapshot().path("systemPrompt").asText());
        assertEquals(2, updated.getTemplateSnapshot().path("version").asInt());
        assertEquals(nextTemplateId.toString(), updated.getTemplateId());
        assertEquals("openai", updated.getDefaultModelProvider());
        assertEquals("gpt-2", updated.getDefaultModelName());
        assertEquals(runSnapshot, chatRuns.findById(run.getId()).orElseThrow()
                .getContextTemplateSnapshot(), "a running run keeps its frozen snapshot");
        assertEquals(grantRows, grants.findBySubjectTypeAndSubjectId(
                "agent_principal", agent.getId()).size(),
                "sync must never materialize a new grant row");
    }

    @Test
    void syncRefusesTemplatePermissionsOutsideTheAgentSnapshot() throws Exception {
        AgentPrincipal agent = createAgent("RestrictedAgent", templateId);
        AgentPrincipal row = principals.findById(agent.getId()).orElseThrow();
        ObjectNode snapshot = ((ObjectNode) row.getTemplateSnapshot()).deepCopy();
        snapshot.set("permissions",
                mapper.readTree("[{\"actionClass\":\"read\",\"resource\":\"*\"}]"));
        row.setTemplateSnapshot(snapshot);
        principals.saveAndFlush(row);

        ResponseEntity<Map> preview = syncDiff(templateId, agent.getId());
        assertEquals(Boolean.FALSE, preview.getBody().get("canApply"), String.valueOf(preview.getBody()));
        assertEquals(List.of("permissions"), preview.getBody().get("blockedFields"));
        ResponseEntity<Map> applied = postSync(templateId, agent.getId(),
                (String) preview.getBody().get("confirmToken"));
        assertEquals(HttpStatus.CONFLICT, applied.getStatusCode(), String.valueOf(applied.getBody()));
        assertEquals("AGENT_TEMPLATE_SYNC_PRIVILEGE_ESCALATION", applied.getBody().get("code"));
        assertEquals("read", principals.findById(agent.getId()).orElseThrow()
                .getTemplateSnapshot().path("permissions").get(0).path("actionClass").asText());
    }

    @Test
    void syncRefusesToolModeAndAllowedToolWidening() throws Exception {
        AgentPrincipal agent = createAgent("ToolAgent", templateId);
        AgentPrincipal row = principals.findById(agent.getId()).orElseThrow();
        ObjectNode snapshot = ((ObjectNode) row.getTemplateSnapshot()).deepCopy();
        snapshot.set("allowedTools", mapper.readTree("[\"file:read\"]"));
        row.setTemplateSnapshot(snapshot);
        principals.saveAndFlush(row);

        ResponseEntity<Map> edited = patchTemplate(templateId, Map.of(
                "toolMode", "workspace",
                "allowedTools", List.of("workspace:*")));
        assertEquals(HttpStatus.OK, edited.getStatusCode(), String.valueOf(edited.getBody()));
        UUID nextTemplateId = UUID.fromString((String) edited.getBody().get("id"));

        ResponseEntity<Map> preview = syncDiff(nextTemplateId, agent.getId());
        assertEquals(Boolean.FALSE, preview.getBody().get("canApply"), String.valueOf(preview.getBody()));
        assertTrue(((List<?>) preview.getBody().get("blockedFields")).contains("toolMode"));
        assertTrue(((List<?>) preview.getBody().get("blockedFields")).contains("allowedTools"));
        ResponseEntity<Map> applied = postSync(nextTemplateId, agent.getId(),
                (String) preview.getBody().get("confirmToken"));
        assertEquals(HttpStatus.CONFLICT, applied.getStatusCode(), String.valueOf(applied.getBody()));
        assertEquals("none", principals.findById(agent.getId()).orElseThrow()
                .getTemplateSnapshot().path("toolMode").asText());
    }

    @Test
    void archivedTemplateIsNotSyncable() throws Exception {
        AgentPrincipal agent = createAgent("ArchivedSyncAgent", templateId);
        ResponseEntity<Map> archived = restClient.exchange(
                url("/api/v1/agent-templates/" + templateId + "/archive"), HttpMethod.POST,
                new HttpEntity<>(bearer(ownerToken)), Map.class);
        assertEquals(HttpStatus.OK, archived.getStatusCode(), String.valueOf(archived.getBody()));
        ResponseEntity<Map> preview = syncDiff(templateId, agent.getId());
        assertEquals(HttpStatus.CONFLICT, preview.getStatusCode(), String.valueOf(preview.getBody()));
        assertEquals("AGENT_TEMPLATE_ARCHIVED", preview.getBody().get("code"));
    }

    private AgentPrincipal createAgent(String name, UUID templateRowId) throws Exception {
        ResponseEntity<Map> created = restClient.exchange(
                url("/api/v1/agent-principals"), HttpMethod.POST,
                new HttpEntity<>(mapper.writeValueAsString(Map.of(
                        "name", name,
                        "templateId", templateRowId.toString())), bearer(ownerToken)), Map.class);
        assertEquals(HttpStatus.CREATED, created.getStatusCode(), String.valueOf(created.getBody()));
        UUID principalId = UUID.fromString((String) created.getBody().get("principalId"));
        return principals.findById(principalId).orElseThrow();
    }

    private ChatRun runningRun(AgentPrincipal agent) throws Exception {
        Session session = sessionService.create(ownerId.toString(), workspaceId.toString(),
                "sync-run-" + UUID.randomUUID(), null, null);
        sessionIds.add(session.getId());
        ChatRun run = new ChatRun(UUID.randomUUID().toString(), session.getId().toString(),
                ownerId.toString(), workspaceId.toString(), "idem-" + UUID.randomUUID(),
                "hash", "openai", "gpt-test", "none", "running");
        run.setAgentPrincipalId(agent.getId());
        run.setContextTemplateSnapshot(mapper.readTree(
                "{\"templateId\":\"" + agent.getTemplateId() + "\","
                        + "\"systemPrompt\":\"prompt-v1\"}"));
        ChatRun saved = chatRuns.saveAndFlush(run);
        runIds.add(saved.getId());
        return saved;
    }

    private ResponseEntity<Map> patchTemplate(UUID templateRowId, Map<String, Object> body)
            throws Exception {
        return restClient.exchange(
                url("/api/v1/agent-templates/" + templateRowId), HttpMethod.PATCH,
                new HttpEntity<>(mapper.writeValueAsString(body), bearer(ownerToken)), Map.class);
    }

    private ResponseEntity<Map> syncDiff(UUID templateRowId, UUID principalId) {
        return restClient.exchange(
                url("/api/v1/agent-templates/" + templateRowId + "/sync-diff?principalId="
                        + principalId), HttpMethod.GET,
                new HttpEntity<>(bearer(ownerToken)), Map.class);
    }

    private ResponseEntity<Map> postSync(UUID templateRowId, UUID principalId, String token)
            throws Exception {
        Map<String, Object> body = token == null
                ? Map.of("principalId", principalId.toString())
                : Map.of("principalId", principalId.toString(), "confirmToken", token);
        return restClient.exchange(
                url("/api/v1/agent-templates/" + templateRowId + "/sync"), HttpMethod.POST,
                new HttpEntity<>(mapper.writeValueAsString(body), bearer(ownerToken)), Map.class);
    }

    private List<Map<?, ?>> fields(ResponseEntity<Map> response) {
        return (List<Map<?, ?>>) response.getBody().get("fields");
    }

    private void savePreset(UUID id, String permissionsJson) throws Exception {
        AgentTemplatePreset preset = new AgentTemplatePreset();
        preset.setScope(AgentTemplate.SCOPE_USER);
        preset.setScopeId(ownerId);
        preset.setPresetId(id);
        preset.setName("sync-preset");
        preset.setPermissions(mapper.readTree(permissionsJson));
        presets.saveAndFlush(preset);
    }

    private void saveTemplate(UUID id, String name, String prompt, String toolMode)
            throws Exception {
        AgentTemplate template = new AgentTemplate();
        template.setId(id);
        template.setScope(AgentTemplate.SCOPE_USER);
        template.setScopeId(ownerId);
        template.setName(name);
        template.setDescription("v1");
        template.setSystemPrompt(prompt);
        template.setToolMode(toolMode);
        template.setModelIntent(mapper.readTree("{\"provider\":\"openai\",\"model\":\"gpt-test\"}"));
        template.setDefaultGrants(mapper.createArrayNode());
        template.setPresetId(presetId);
        template.setCreatedBy(ownerId);
        template.setVersion(1);
        template.setStatus(AgentTemplate.STATUS_ACTIVE);
        templates.saveAndFlush(template);
    }

    private void addGrant(String actionClass, String resource) throws Exception {
        var grant = new com.cc01cc.p.xihe.cp.entity.AuthorizationGrant();
        grant.setId(UUID.randomUUID());
        grant.setSubjectType("user");
        grant.setSubjectId(ownerId);
        grant.setGranterType("user");
        grant.setGranterId(ownerId);
        grant.setSource("assigned");
        grant.setReadState("read");
        grant.setPermissions(mapper.readTree(
                "[{\"actionClass\":\"" + actionClass + "\",\"resource\":\"" + resource + "\"}]"));
        grants.saveAndFlush(grant);
    }

    private HttpHeaders bearer(String token) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(token);
        headers.set("Content-Type", "application/json");
        return headers;
    }
}
