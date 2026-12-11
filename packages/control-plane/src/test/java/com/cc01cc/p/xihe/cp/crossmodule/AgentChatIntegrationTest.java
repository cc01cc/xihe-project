package com.cc01cc.p.xihe.cp.crossmodule;

import com.cc01cc.p.xihe.cp.integration.TestDataFactory;
import com.cc01cc.p.xihe.cp.integration.WorkspaceFixture;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.containing;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.matchingJsonPath;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.awaitility.Awaitility.await;

import com.cc01cc.p.xihe.cp.chat.SseEmitterManager;
import com.cc01cc.p.xihe.cp.config.ConfigService;
import com.cc01cc.p.xihe.cp.config.JwtTokenProvider;
import com.cc01cc.p.xihe.cp.principal.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.workspace.entity.Workspace;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceAgent;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceRole;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import tools.jackson.databind.JsonNode;
import org.mockito.ArgumentCaptor;
import com.cc01cc.p.xihe.cp.principal.repository.AgentPrincipalRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionRepository;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceAgentRepository;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceRepository;
import com.cc01cc.p.xihe.cp.principal.service.AgentPrincipalService;
import com.cc01cc.p.xihe.cp.principal.service.AgentTemplateService;
import com.cc01cc.p.xihe.cp.chat.service.BranchPathService;
import com.cc01cc.p.xihe.cp.status.HealthMonitor;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;

class AgentChatIntegrationTest extends AbstractWireMockPgTest {

    /**
     * PLAN-0439: the published model-config revision must pass the chat
     * Type validator; this is the built-in openai-chat-completions body shape.
     */
    private static final String CHAT_BODY_SOURCE = "{\"model\":\"${xh.model}\","
            + "\"messages\":[{\"role\":\"system\",\"content\":\"${xh.agent_instructions}\"},"
            + "\"${xh.conversation_history}\",{\"role\":\"user\",\"content\":\"${xh.user_input}\"}],"
            + "\"tools\":[\"${xh.tools}\"],\"stream\":true}";

    @DynamicPropertySource
    static void configureProperties(DynamicPropertyRegistry registry) {
        registry.add("cp.agent-url", () -> "http://localhost:" + wireMock.port() + "/internal/v1/agent/chat");
        registry.add("cp.agent-base-url", () -> "http://localhost:" + wireMock.port());
        registry.add("cp.mcp.runtime-url", () -> "http://localhost:" + wireMock.port());
    }

    @Autowired
    private SseEmitterManager sseEmitterManager;

    @Autowired
    private WorkspaceRepository workspaceRepository;

    @Autowired
    private com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceRootRepository workspaceRootRepository;

    @Autowired
    private WorkspaceFixture workspaceFixture;

    @Autowired
    private WorkspaceAgentRepository workspaceAgentRepository;

    @Autowired
    private SessionRepository sessionRepository;

    @Autowired
    private com.cc01cc.p.xihe.cp.provider.repository.ProviderConnectionRepository providerConnectionRepository;

    @Autowired
    private com.cc01cc.p.xihe.cp.provider.service.ApiRequestTemplateService apiRequestTemplates;

    @Autowired
    private AgentPrincipalRepository agentPrincipalRepository;

    @Autowired
    private JwtTokenProvider jwtTokenProvider;

    @Autowired
    private HealthMonitor healthMonitor;

    @Autowired
    private ConfigService configService;

    @Autowired
    private AgentPrincipalService agentPrincipalService;

    @Autowired
    private AgentTemplateService agentTemplateService;

    @Autowired
    private BranchPathService branchPathService;

    @Autowired
    private com.cc01cc.p.xihe.cp.chat.repository.ChatRunRepository chatRunRepository;

    @Value("${cp.agent-api-token:}")
    private String agentApiToken;

    @Value("${cp.runtime-inbound-token:}")
    private String runtimeInboundToken;

    private String token;
    private String userId;
    private String workspaceId;
    private String principalId;
    private tools.jackson.databind.JsonNode principalPermissions;

    @BeforeEach
    void setUp() {
        super.setUp();
        wireMock.resetAll();
        wireMock.stubFor(get(urlEqualTo("/internal/v1/agent/health"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("{\"status\":\"ok\",\"liveness\":\"up\",\"llmReady\":\"ready\",\"configRevision\":\"test-revision\"}")));
        healthMonitor.pollHealth();
        token = registerAndLogin();

        userId = jwtTokenProvider.getUserIdFromToken(token);
        Workspace ws = TestDataFactory.directAttachWorkspace("Agent Test");
        ws = workspaceRepository.save(ws);
        com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceRoot defaultRoot =
                workspaceRootRepository.saveAndFlush(
                        new com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceRoot(
                                UUID.randomUUID(), ws.getId(), 0, ws.getHostPath(), "system:test"));
        ws.setDefaultWorkingRootId(defaultRoot.getId());
        ws = workspaceRepository.saveAndFlush(ws);
        workspaceId = ws.getId().toString();
        workspaceFixture.bindWorkspaceRole(workspaceId, userId, WorkspaceRole.OWNER);
        token = jwtTokenProvider.createAccessToken(userId, jwtTokenProvider.getEmailFromToken(token), "USER", workspaceId, 0);

        var defaultTemplate = agentTemplateService.resolveForCreation(userId, workspaceId, null);
        AgentPrincipal principal = agentPrincipalService.createPrincipal(
                userId, "AgentChatTestPrincipal", null, defaultTemplate.snapshot());
        principalId = principal.getId().toString();
        principalPermissions = principal.getTemplateSnapshot().get("permissions");
        workspaceAgentRepository.saveAndFlush(new WorkspaceAgent(
                principalId, workspaceId, principalPermissions.deepCopy()));

        assertTrue(workspaceFixture.isMember(UUID.fromString(workspaceId), UUID.fromString(userId)),
                "Workspace membership binding should exist");

        when(sseEmitterManager.hasEmitter(anyString())).thenReturn(true);
    }

    @Test
    void chatForwardsToAgentWithCorrectHeadersAndBody() {
        String sessionId = UUID.randomUUID().toString();
        createAgentSession(sessionId, "Agent body test");

        wireMock.stubFor(post(urlEqualTo("/internal/v1/agent/chat"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "text/event-stream")
                        .withBody("event: done\ndata: {\"content\":\"Hello!\"}\n\n")));

        Map<String, Object> body = Map.of(
                "sessionId", sessionId,
                "branchId", branchPathService.ensureRootBranchId(sessionId),
                "content", "Hello",
                "toParticipantIds", primaryTargets(sessionId),
                "userId", userId,
                "workspaceId", workspaceId
        );

        ResponseEntity<Map> response = restClient.exchange(
                url("/api/v1/chat"),
                HttpMethod.POST,
                entityWithAuth(body, token),
                Map.class);

        assertEquals(HttpStatus.ACCEPTED, response.getStatusCode());

        try {
            Thread.sleep(500);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }

        wireMock.verify(postRequestedFor(urlEqualTo("/internal/v1/agent/chat"))
                .withHeader("Authorization", equalTo("Bearer " + agentApiToken))
                .withHeader("Content-Type", containing("application/json"))
                .withRequestBody(matchingJsonPath("$.sessionId"))
                .withRequestBody(matchingJsonPath("$.content"))
                .withRequestBody(matchingJsonPath("$.contextTemplateSnapshot.templateId"))
                .withRequestBody(matchingJsonPath("$.stream", equalTo("true"))));

        String forwardedBody = wireMock.findAll(postRequestedFor(urlEqualTo("/internal/v1/agent/chat")))
                .getFirst().getBodyAsString();
        for (String authorityField : List.of(
                "agentPrincipalId", "principalId", "roleId", "scope", "grants", "capabilities",
                "approvalRequestId", "approvalGrant", "authorizedTools")) {
            assertFalse(forwardedBody.contains("\"" + authorityField + "\""),
                    "CP→Agent payload must not include authority-bearing field " + authorityField);
        }
    }

    @Test
    void chatForwardsOnlyResolvedAgentInstructionsNotPrincipalAuthority() {
        AgentPrincipal principal = agentPrincipalRepository.findById(UUID.fromString(principalId)).orElseThrow();
        var snapshot = (tools.jackson.databind.node.ObjectNode) principal.getTemplateSnapshot().deepCopy();
        snapshot.put("systemPrompt", "Use the CP-selected instructions only.");
        principal.setTemplateSnapshot(snapshot);
        agentPrincipalRepository.saveAndFlush(principal);

        String sessionId = UUID.randomUUID().toString();
        createAgentSession(sessionId, "Safe Agent instructions");
        wireMock.stubFor(post(urlEqualTo("/internal/v1/agent/chat"))
                .willReturn(aResponse().withStatus(200).withHeader("Content-Type", "text/event-stream")
                        .withBody("event: done\ndata: {\"content\":\"ok\"}\n\n")));

        ResponseEntity<Map> response = restClient.exchange(
                url("/api/v1/chat"), HttpMethod.POST,
                entityWithAuth(Map.of(
                        "sessionId", sessionId,
                        "branchId", branchPathService.ensureRootBranchId(sessionId),
                        "content", "safe profile",
                        "toParticipantIds", primaryTargets(sessionId),
                        "userId", userId,
                        "workspaceId", workspaceId), token), Map.class);
        assertEquals(HttpStatus.ACCEPTED, response.getStatusCode());

        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> wireMock.verify(
                postRequestedFor(urlEqualTo("/internal/v1/agent/chat"))
                        .withRequestBody(matchingJsonPath("$.instructions",
                                equalTo("Use the CP-selected instructions only.")))
                        .withRequestBody(matchingJsonPath("$.contextTemplateSnapshot.templateId"))));
        String forwarded = wireMock.findAll(postRequestedFor(urlEqualTo("/internal/v1/agent/chat")))
                .getFirst().getBodyAsString();
        for (String authorityField : List.of("agentPrincipalId", "principalId", "roleId", "scope",
                "grants", "permissions", "capabilities", "authorizedTools")) {
            assertFalse(forwarded.contains("\"" + authorityField + "\""),
                    "Only resolved instructions may cross CP→Agent; payload included " + authorityField);
        }
    }

    @Test
    void chatAddsOnlyPathBasedComponentSourcesToAgentPayload() {
        String templateId = UUID.randomUUID().toString();
        String componentId = UUID.randomUUID().toString();
        String sessionId = UUID.randomUUID().toString();
        // PLAN-0439/0485: pinned templates live in model-config; the
        // published record must pass the chat Type validator, and the tree
        // `components` array travels inside the pinned template (the admission
        // snapshot copies it into contextTemplateSnapshot.template.components).
        var template = objectMapper.createObjectNode();
        template.put("id", templateId).put("version", 1).put("name", "tree").put("description", "d")
                .put("apiTypeId", "openai-chat-completions").put("apiTypeVersion", 1)
                .put("bodySource", CHAT_BODY_SOURCE).put("status", "published")
                .put("document", "{{component:" + componentId + "}}");
        var component = template.putArray("components").addObject();
        component.put("instanceId", componentId).put("type", "workspace_tree").put("enabled", true);
        component.putObject("config").put("root", "session_workspace").put("maxDepth", 2)
                .put("includeFiles", true).put("maxEntries", 20);
        ResponseEntity<Map> written = restClient.exchange(
                url("/api/v1/config/user/model-config"), HttpMethod.PUT,
                entityWithAuth(Map.of("templates", "[" + template + "]"), token), Map.class);
        assertEquals(HttpStatus.OK, written.getStatusCode(), String.valueOf(written.getBody()));
        createAgentSession(sessionId, "Tree component");
        Session session = sessionRepository.findById(UUID.fromString(sessionId)).orElseThrow();
        session.setContextTemplateLayer("user");
        session.setContextTemplateId(UUID.fromString(templateId));
        session.setContextTemplateVersion(1);
        sessionRepository.saveAndFlush(session);

        wireMock.stubFor(post(urlPathMatching("/internal/v1/runtime/workspaces/.*/files/list"))
                .willReturn(okJson("{\"entries\":[{\"name\":\"README.md\",\"path\":\"README.md\","
                        + "\"is_dir\":false,\"is_symlink\":false}]}")));
        wireMock.stubFor(post(urlEqualTo("/internal/v1/agent/chat"))
                .willReturn(aResponse().withStatus(200).withHeader("Content-Type", "text/event-stream")
                        .withBody("event: done\ndata: {\"content\":\"ok\"}\n\n")));
        ResponseEntity<Map> accepted = restClient.exchange(url("/api/v1/chat"), HttpMethod.POST,
                entityWithAuth(Map.of("sessionId", sessionId,
                        "branchId", branchPathService.ensureRootBranchId(sessionId),
                        "content", "paths only",
                        "toParticipantIds", primaryTargets(sessionId)), token), Map.class);
        assertEquals(HttpStatus.ACCEPTED, accepted.getStatusCode());
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> wireMock.verify(
                postRequestedFor(urlEqualTo("/internal/v1/agent/chat"))
                        .withRequestBody(matchingJsonPath("$['componentSources']['" + componentId + "']['status']"))));
        String forwarded = wireMock.findAll(postRequestedFor(urlEqualTo("/internal/v1/agent/chat")))
                .getFirst().getBodyAsString();
        assertTrue(forwarded.contains("README.md"));
        assertFalse(forwarded.contains("agentPrincipalId"));
        assertFalse(forwarded.contains("agent_permissions_snapshot"));
        wireMock.verify(postRequestedFor(urlPathMatching("/internal/v1/runtime/workspaces/.*/files/list"))
                .withHeader("X-Runtime-Inbound-Token", equalTo(runtimeInboundToken)));
    }

    @Test
    void chatForwardsStreamingRequestToAgent() {
        String sessionId = UUID.randomUUID().toString();
        createAgentSession(sessionId, "Chat Stream Test");

        wireMock.stubFor(post(urlEqualTo("/internal/v1/agent/chat"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "text/event-stream")
                        .withBody("event: token\ndata: {\"content\":\"chunk-1\"}\n\n"
                                + "event: token\ndata: {\"content\":\"chunk-2\"}\n\n"
                                + "event: done\ndata: {\"type\":\"done\"}\n\n")));

        Map<String, Object> body = Map.of(
                "sessionId", sessionId,
                "branchId", branchPathService.ensureRootBranchId(sessionId),
                "content", "Execute this",
                "toParticipantIds", primaryTargets(sessionId),
                "workspaceId", workspaceId,
                "userId", userId
        );

        ResponseEntity<Map> response = restClient.exchange(
                url("/api/v1/chat"),
                HttpMethod.POST,
                entityWithAuth(body, token),
                Map.class);

        assertEquals(HttpStatus.ACCEPTED, response.getStatusCode());
        try {
            Thread.sleep(500);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        wireMock.verify(postRequestedFor(urlEqualTo("/internal/v1/agent/chat"))
                .withHeader("Authorization", equalTo("Bearer " + agentApiToken))
                .withRequestBody(matchingJsonPath("$.stream", equalTo("true")))
                .withRequestBody(matchingJsonPath("$.runId")));
    }

    @Test
    void chatForwardsOnlyTheAdmissionFrozenRunConfig() {
        String sessionId = UUID.randomUUID().toString();
        createAgentSession(sessionId, "Agent runConfig test");
        UUID uid = UUID.fromString(userId);
        UUID wid = UUID.fromString(workspaceId);
        configService.putLayer("user", "model-config",
                Map.of("modelParams", "{\"m-1\":{\"temperature\":0.5}}"), "test", uid, null);
        configService.putLayer("user", "agent-profile",
                Map.of("userName", "Alice"), "test", uid, null);
        configService.putLayer("user", "rag",
                Map.of("chunkSize", "512"), "test", uid, null);
        // PLAN-0485: the embedding domain is a whole-unit profile and never travels as a layer
        // override. D-1122 / PLAN-0766 T2.4 (cp-2): the four model domains LEFT the workspace
        // layer by design; agent-config is the only surviving workspace-writable chat domain.
        ConfigService.ConfigAccessException refused = assertThrows(ConfigService.ConfigAccessException.class,
                () -> configService.putLayer("workspace", "model-config",
                        Map.of("modelParams", "{\"m-1\":{\"temperature\":0.2}}"), "test", uid, wid));
        assertTrue(refused.getMessage().contains("workspace layer"), refused.getMessage());
        configService.putLayer("workspace", "agent-config",
                Map.of("useRegistry", "true"), "test", uid, wid);
        String participantId = sessionParticipantService
                .participantIdForPrincipal(UUID.fromString(sessionId), UUID.fromString(principalId))
                .orElseThrow()
                .toString();

        wireMock.stubFor(post(urlEqualTo("/internal/v1/agent/chat"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "text/event-stream")
                        .withBody("event: done\ndata: {\"type\":\"done\"}\n\n")));

        Map<String, Object> body = Map.of(
                "sessionId", sessionId,
                "branchId", branchPathService.ensureRootBranchId(sessionId),
                "content", "Hello runConfig",
                "userId", userId,
                "workspaceId", workspaceId,
                "toParticipantIds", List.of(participantId)
        );

        ResponseEntity<Map> response = restClient.exchange(
                url("/api/v1/chat"),
                HttpMethod.POST,
                entityWithAuth(body, token),
                Map.class);

        assertEquals(HttpStatus.ACCEPTED, response.getStatusCode());
        try {
            Thread.sleep(500);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }

        wireMock.verify(postRequestedFor(urlEqualTo("/internal/v1/agent/chat"))
                .withRequestBody(matchingJsonPath("$.runConfig.values"))
                .withRequestBody(matchingJsonPath("$.runConfig.digest"))
                .withRequestBody(matchingJsonPath("$.runConfig.boundsRevision")));

        String forwarded = wireMock.findAll(postRequestedFor(urlEqualTo("/internal/v1/agent/chat")))
                .getFirst().getBodyAsString();
        JsonNode payload = objectMapper.readTree(forwarded);
        assertTrue(payload.path("runConfig").path("values").isObject(),
                "runConfig.values must carry the frozen per-domain value map");
        assertFalse(payload.path("runConfig").path("digest").asText("").isBlank());
        assertFalse(payload.path("runConfig").path("boundsRevision").asText("").isBlank());
        assertFalse(payload.has("userOverrides"),
                "the dispatch payload must not restore the retired userOverrides field");
        assertFalse(payload.has("workspaceOverrides"),
                "the dispatch payload must not restore the retired workspaceOverrides field");

        configService.deleteKey("user", "model-config", "modelParams", "test", uid, null);
        configService.deleteKey("user", "agent-profile", "userName", "test", uid, null);
        configService.deleteKey("user", "rag", "chunkSize", "test", uid, null);
        configService.deleteKey("workspace", "agent-config", "useRegistry", "test", uid, wid);
    }

    @Test
    void chatReturns202EvenWhenAgentFails() {
        String sessionId = UUID.randomUUID().toString();
        createAgentSession(sessionId, "Agent failure test");

        wireMock.stubFor(post(urlEqualTo("/internal/v1/agent/chat"))
                .willReturn(aResponse().withStatus(500)));

        Map<String, Object> body = Map.of(
                "sessionId", sessionId,
                "branchId", branchPathService.ensureRootBranchId(sessionId),
                "content", "Hi",
                "toParticipantIds", primaryTargets(sessionId),
                "userId", userId,
                "workspaceId", workspaceId
        );

        ResponseEntity<Map> response = restClient.exchange(
                url("/api/v1/chat"),
                HttpMethod.POST,
                entityWithAuth(body, token),
                Map.class);

        assertEquals(HttpStatus.ACCEPTED, response.getStatusCode());
        try {
            Thread.sleep(500);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        wireMock.verify(postRequestedFor(urlEqualTo("/internal/v1/agent/chat")));
    }

    @Test
    void chatWithoutAuthReturns401() {
        Map<String, Object> body = Map.of("sessionId", "no-auth", "content", "Hello");

        ResponseEntity<Map> response = restClient.postForEntity(
                url("/api/v1/chat"), body, Map.class);

        assertEquals(HttpStatus.UNAUTHORIZED, response.getStatusCode());
    }

    /**
     * PLAN-0670 M2c / BL-293: the terminal {@code done.agentContextTruncation} object is relayed to the
     * UI AND persisted into {@code chat_runs.context_truncation}; both must be the same object (no
     * re-derivation). This is the real CP→Agent(fake WireMock)→CP relay→DB link.
     */
    @Test
    void doneAgentContextTruncationIsStoredAndEqualsTheRelayedSseObject() throws Exception {
        String sessionId = UUID.randomUUID().toString();
        createAgentSession(sessionId, "Truncation durable test");

        String markerJson = "{\"droppedMessages\":500,\"keptMessages\":2000,"
                + "\"keptBytes\":1030000,\"droppedBytes\":9270000,"
                + "\"limitMessages\":2000,\"limitBytes\":8388608,\"strategy\":\"newestKeep\"}";
        wireMock.stubFor(post(urlEqualTo("/internal/v1/agent/chat"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "text/event-stream")
                        .withBody("event: done\ndata: {\"type\":\"done\",\"outcome\":\"success\","
                                + "\"agentContextTruncation\":" + markerJson + "}\n\n")));

        ResponseEntity<Map> response = restClient.exchange(
                url("/api/v1/chat"),
                HttpMethod.POST,
                entityWithAuth(Map.of(
                        "sessionId", sessionId,
                        "branchId", branchPathService.ensureRootBranchId(sessionId),
                        "content", "truncation durable",
                        "toParticipantIds", primaryTargets(sessionId),
                        "userId", userId,
                        "workspaceId", workspaceId), token),
                Map.class);
        assertEquals(HttpStatus.ACCEPTED, response.getStatusCode());

        JsonNode expected = objectMapper.readTree(markerJson);
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> {
            var run = chatRunRepository
                    .findFirstBySessionIdOrderByCreatedAtDescIdDesc(sessionId).orElseThrow();
            assertNotNull(run.getContextTruncation(), "terminal write must persist the marker");
            assertEquals(expected, run.getContextTruncation(),
                    "durable jsonb must equal the Agent's done.agentContextTruncation object");
            assertEquals("succeeded", run.getStatus());
        });

        // The durable row commits before the SSE relay writes the done event (same run, later hop),
        // so a bare verify() races the relay. Wait for the relay instead of the durable row.
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> {
            ArgumentCaptor<Object> payloads = ArgumentCaptor.forClass(Object.class);
            verify(sseEmitterManager, Mockito.atLeastOnce())
                    .send(eq(sessionId), eq("done"), payloads.capture(), any());
            Map<?, ?> relayedDone = payloads.getAllValues().stream()
                    .filter(value -> value instanceof Map<?, ?> map && map.containsKey("agentContextTruncation"))
                    .map(value -> (Map<?, ?>) value)
                    .findFirst()
                    .orElseThrow(() -> new AssertionError("relayed done must carry agentContextTruncation"));
            assertEquals(expected, objectMapper.valueToTree(relayedDone.get("agentContextTruncation")),
                    "durable value and the relayed SSE value must be the same object");
        });
    }

    /**
     * task-2088 superseded PLAN-0647 D-678: a Run resolves and freezes a workspace working root at
     * admission, so a workspace-less Session cannot start a Run. The request fails closed with
     * WORKING_ROOT_REQUIRED and leaves a failed trace Run; the Agent is never called.
     */
    @Test
    void workspaceLessChatFailsClosedAtWorkingRootAdmission() {
        String sessionId = UUID.randomUUID().toString();
        Session session = new Session(null, userId, "pure chat");
        session.setId(UUID.fromString(sessionId));
        com.cc01cc.p.xihe.cp.chat.ChatBindingTestSupport.bindNewChatConnection(
                session, providerConnectionRepository, apiRequestTemplates, userId);
        sessionRepository.saveAndFlush(session);
        bindPrimaryParticipant(sessionId, principalId);

        wireMock.stubFor(post(urlEqualTo("/internal/v1/agent/chat"))
                .willReturn(aResponse().withStatus(200)
                        .withHeader("Content-Type", "text/event-stream")
                        .withBody("event: done\ndata: {\"content\":\"ok\"}\n\n")));

        ResponseEntity<Map> refused = restClient.exchange(url("/api/v1/chat"), HttpMethod.POST,
                entityWithAuth(Map.of("sessionId", sessionId,
                        "branchId", branchPathService.ensureRootBranchId(sessionId),
                        "content", "pure chat",
                        "toParticipantIds", primaryTargets(sessionId)), token), Map.class);
        assertEquals(HttpStatus.CONFLICT, refused.getStatusCode(), String.valueOf(refused.getBody()));
        assertEquals("WORKING_ROOT_REQUIRED", refused.getBody().get("code"));
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> {
            var runs = chatRunRepository.findBySessionIdOrderByCreatedAtDescIdDesc(
                    sessionId, org.springframework.data.domain.Pageable.ofSize(10));
            assertFalse(runs.isEmpty(), "the refused admission leaves a trace Run");
            assertNull(runs.getFirst().getWorkspaceId(),
                    "D-47-05: the Run's workspace is the Session's NULL, never a fallback");
            assertEquals("failed", runs.getFirst().getStatus());
            assertEquals("WORKING_ROOT_REQUIRED", runs.getFirst().getErrorCode());
            wireMock.verify(0, postRequestedFor(urlEqualTo("/internal/v1/agent/chat")));
        });
    }
    private void createAgentSession(String sessionId, String title) {
        Session session = new Session(workspaceId, userId, title);
        session.setId(UUID.fromString(sessionId));
        com.cc01cc.p.xihe.cp.chat.ChatBindingTestSupport.bindNewChatConnection(
                session, providerConnectionRepository, apiRequestTemplates, userId);
        sessionRepository.saveAndFlush(session);
        bindPrimaryParticipant(sessionId, principalId);
    }

    /** task-1673: a run-producing send must address the primary Agent participant explicitly. */
    private List<String> primaryTargets(String sessionId) {
        return List.of(sessionParticipantService
                .participantIdForPrincipal(UUID.fromString(sessionId), UUID.fromString(principalId))
                .orElseThrow()
                .toString());
    }

    @TestConfiguration
    static class TestMockConfig {

        @Bean
        @Primary
        SseEmitterManager testSseEmitterManager() {
            return Mockito.mock(SseEmitterManager.class);
        }
    }
}
