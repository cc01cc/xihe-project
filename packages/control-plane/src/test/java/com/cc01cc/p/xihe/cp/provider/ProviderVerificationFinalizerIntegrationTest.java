package com.cc01cc.p.xihe.cp.provider;

import com.cc01cc.p.xihe.cp.AbstractIntegrationTest;
import com.cc01cc.p.xihe.cp.auth.AuthResponse;
import com.cc01cc.p.xihe.cp.auth.RegisterRequest;
import com.cc01cc.p.xihe.cp.chat.ChatBindingTestSupport;
import com.cc01cc.p.xihe.cp.chat.SseEmitterManager;
import com.cc01cc.p.xihe.cp.config.ConfigService;
import com.cc01cc.p.xihe.cp.config.FirstRunContentSeeder;
import com.cc01cc.p.xihe.cp.config.TenantContext;
import com.cc01cc.p.xihe.cp.principal.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
import com.cc01cc.p.xihe.cp.provider.entity.ProviderConnection;
import com.cc01cc.p.xihe.cp.integration.TestDataFactory;
import com.cc01cc.p.xihe.cp.integration.WorkspaceFixture;
import com.cc01cc.p.xihe.cp.principal.repository.AgentPrincipalRepository;
import com.cc01cc.p.xihe.cp.chat.repository.ChatRunRepository;
import com.cc01cc.p.xihe.cp.provider.repository.ProviderConnectionRepository;
import com.cc01cc.p.xihe.cp.chat.service.BranchPathService;
import com.cc01cc.p.xihe.cp.status.HealthMonitor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

/** P0: provider verify and the next Session creation share one durable default state. */
class ProviderVerificationFinalizerIntegrationTest extends AbstractIntegrationTest {

    @Autowired private WorkspaceFixture workspaceFixture;
    @Autowired private ProviderConnectionRepository providerConnections;
    @Autowired private ProviderVerificationFinalizer finalizer;
    @Autowired private ConfigService configService;
    @Autowired private FirstRunContentSeeder firstRunContentSeeder;
    @Autowired private AgentPrincipalRepository agentPrincipals;
    @Autowired private ApiInputTypeService apiInputTypes;
    @Autowired private ObjectMapper json;
    @Autowired private BranchPathService branchPaths;
    @Autowired private ChatRunRepository chatRuns;

    @MockitoSpyBean private SseEmitterManager sseEmitterManager;
    @MockitoSpyBean private HealthMonitor healthMonitor;

    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5)).build();

    @Test
    void verifyFillsProfileAndSeededAgentThenSessionCreationSucceeds() throws Exception {
        Fixture fixture = fixture("finalizer-ready");
        String leadId = createLead(fixture);
        ProviderConnection connection = readyChatFixture(
                fixture, "deepseek", "deepseek-flash", "finalizer-ready");
        ProviderConnection opencode = unverifiedChatFixture(
                fixture, "opencode-go", "opencode-default", "finalizer-opencode");
        assertEquals(ProviderConnection.STATUS_UNVERIFIED, opencode.getStatus());

        Reply verified = send(fixture, "POST",
                "/api/v1/provider-connections/" + connection.getId() + "/verify", null);

        assertEquals(200, verified.status(), String.valueOf(verified.body()));
        assertEquals("READY", verified.body().path("connection").path("status").asText());

        ConfigService.EffectiveLlmProfile profile = configService.effectiveLlmProfile(
                UUID.fromString(fixture.ownerId()), UUID.fromString(fixture.workspaceId()));
        assertNotNull(profile.profile(), "verify must leave an effective default profile");
        assertEquals("deepseek", profile.profile().providerId());
        assertEquals(connection.getConnectionKey(), profile.profile().connectionKey());
        assertEquals("deepseek-flash", profile.profile().model());
        assertEquals("user", profile.profileScope());

        AgentPrincipal lead = agentPrincipals.findById(UUID.fromString(leadId)).orElseThrow();
        assertEquals("deepseek", lead.getDefaultModelProvider());
        assertEquals("deepseek-flash", lead.getDefaultModelName());
        assertEquals(List.of("deepseek"), readyChatProviders(fixture),
                "after the DeepSeek verify, DeepSeek is the only READY chat provider in this owner scope");
        assertEquals(ProviderConnection.STATUS_UNVERIFIED,
                providerConnections.findById(opencode.getId()).orElseThrow().getStatus(),
                "an unconfigured OpenCode default must stay UNVERIFIED and must not block chat");

        Reply created = send(fixture, "POST", "/api/v1/sessions",
                "{\"agentPrincipalId\":\"" + leadId + "\",\"title\":\"ready session\"}");
        assertEquals(201, created.status(), String.valueOf(created.body()));
        assertEquals("", created.body().path("modelProvider").asText(),
                "task-2197 keeps the verified Agent intent on the target, not as a Session binding");
        assertEquals("", created.body().path("providerConnectionId").asText(),
                "a connection-less Agent default must not create a fake Session binding");

        TenantContext.setUserId(fixture.ownerId());
        TenantContext.setWorkspaceId(fixture.workspaceId());
        try {
            ProviderVerificationFinalizer.Result repeated =
                    finalizer.finalizeAfterVerify(providerConnections.findById(connection.getId()).orElseThrow());
            assertFalse(repeated.profileUpdated(), "a repeated finalizer must not rewrite the profile");
            assertEquals(0, repeated.agentsUpdated(), "the same Agent write must not repeat");
            assertFalse(repeated.defaultAgentUpdated());
        } finally {
            TenantContext.clear();
        }
    }

    @Test
    void skippedSeedStateStillFinalizesDefaultAgentAndAllSeededModelIntents() throws Exception {
        Fixture fixture = fixture("finalizer-skipped-seed");
        String leadId = createAgent(fixture, "Lead");
        String workerAId = createAgent(fixture, "WorkerA");
        String workerBId = createAgent(fixture, "WorkerB");

        Map<?, ?> groups = (Map<?, ?>) firstRunContentSeeder.statusSnapshot().get("groups");
        Map<?, ?> defaultAgentSet = (Map<?, ?>) groups.get("defaultAgentSet");
        assertEquals("skipped", defaultAgentSet.get("status"),
                "the test profile must preserve the legacy skipped seed state");

        ProviderConnection connection = readyChatFixture(
                fixture, "deepseek", "deepseek-flash", "finalizer-skipped-seed");
        Reply verified = send(fixture, "POST",
                "/api/v1/provider-connections/" + connection.getId() + "/verify", null);
        assertEquals(200, verified.status(), String.valueOf(verified.body()));

        assertEquals(leadId, configService.resolve(
                        "agent-config", "defaultAgentPrincipalId",
                        UUID.fromString(fixture.ownerId()), UUID.fromString(fixture.workspaceId())),
                "an empty workspace default Agent must be filled with the seeded Lead");
        for (String principalId : List.of(leadId, workerAId, workerBId)) {
            AgentPrincipal agent = agentPrincipals.findById(UUID.fromString(principalId)).orElseThrow();
            assertEquals("deepseek", agent.getDefaultModelProvider(), agent.getName());
            assertEquals("deepseek-flash", agent.getDefaultModelName(), agent.getName());
        }
    }

    @Test
    void verifyNeverOverwritesAnExistingEffectiveProfile() throws Exception {
        Fixture fixture = fixture("finalizer-existing");
        ProviderConnection existing = ChatBindingTestSupport.ensureChatConnection(
                providerConnections, "USER", fixture.ownerId(), "existing-profile");
        configService.putLayer("user", "model-config",
                Map.of("profile", profile(existing, "preserved-model")),
                "test", UUID.fromString(fixture.ownerId()), null);
        String preservedDefaultAgent = UUID.randomUUID().toString();
        configService.putLayer("workspace", "agent-config",
                Map.of("defaultAgentPrincipalId", preservedDefaultAgent),
                "test", UUID.fromString(fixture.ownerId()), UUID.fromString(fixture.workspaceId()));
        ProviderConnection deepseek = readyChatFixture(
                fixture, "deepseek", "deepseek-flash", "finalizer-existing-deepseek");

        Reply verified = send(fixture, "POST",
                "/api/v1/provider-connections/" + deepseek.getId() + "/verify", null);

        assertEquals(200, verified.status(), String.valueOf(verified.body()));
        ConfigService.EffectiveLlmProfile profile = configService.effectiveLlmProfile(
                UUID.fromString(fixture.ownerId()), UUID.fromString(fixture.workspaceId()));
        assertNotNull(profile.profile());
        assertEquals(existing.getProviderId(), profile.profile().providerId());
        assertEquals(existing.getConnectionKey(), profile.profile().connectionKey());
        assertEquals("preserved-model", profile.profile().model());
        assertEquals(preservedDefaultAgent, configService.resolve(
                        "agent-config", "defaultAgentPrincipalId",
                        UUID.fromString(fixture.ownerId()), UUID.fromString(fixture.workspaceId())),
                "an existing default Agent is intent and must not be overwritten");
    }

    @Test
    void twoReadyProviderConnectionsWithoutIntentFailClosedAsProviderRequired() throws Exception {
        Fixture fixture = fixture("finalizer-ambiguous");
        String leadId = createLead(fixture);
        ProviderConnection first = readyChatFixture(
                fixture, "deepseek", "deepseek-flash", "finalizer-ambiguous-a");
        ProviderConnection second = readyChatFixture(
                fixture, "deepseek", "deepseek-v4-pro", "finalizer-ambiguous-b");
        assertEquals("READY", first.getStatus());
        assertEquals("READY", second.getStatus());

        Reply verified = send(fixture, "POST",
                "/api/v1/provider-connections/" + first.getId() + "/verify", null);
        assertEquals(200, verified.status(), String.valueOf(verified.body()));
        assertNull(configService.effectiveLlmProfile(
                        UUID.fromString(fixture.ownerId()), UUID.fromString(fixture.workspaceId())).profile(),
                "two READY chat connections are ambiguous; finalizer must not pick one");
        assertNull(agentPrincipals.findById(UUID.fromString(leadId)).orElseThrow()
                        .getDefaultModelProvider(),
                "a skipped finalizer must not partially bind the seeded Agent");

        Reply created = send(fixture, "POST", "/api/v1/sessions",
                "{\"agentPrincipalId\":\"" + leadId + "\",\"title\":\"must fail\"}");
        assertEquals(201, created.status(),
                "task-2197 keeps Session creation independent of a model binding: " + created.body());
        assertEquals("", created.body().path("modelProvider").asText());
        Reply bound = send(fixture, "POST",
                "/api/v1/sessions/" + created.body().path("id").asText() + "/bind-defaults", null);
        assertEquals(400, bound.status(), String.valueOf(bound.body()));
        assertEquals("PROVIDER_REQUIRED", bound.body().path("code").asText(),
                "without an Agent or profile provider intent, ready connections must not be guessed: "
                        + bound.body());
    }

    @Test
    void aNonChatConnectionIsNeverPromotedToDefault() throws Exception {
        Fixture fixture = fixture("finalizer-embedding");
        String leadId = createLead(fixture);
        ProviderConnection embedding = new ProviderConnection();
        embedding.setId(UUID.randomUUID());
        embedding.setOwnerType(ProviderConnection.OWNER_USER);
        embedding.setOwnerId(fixture.ownerId());
        embedding.setProviderId("custom-openai-compatible");
        embedding.setConnectionKey("embedding-only-" + UUID.randomUUID().toString().substring(0, 8));
        embedding.setApiTypeId("openai-embeddings");
        embedding.setApiTypeVersion(1);
        embedding.setLabel("embedding-only-" + UUID.randomUUID().toString().substring(0, 8));
        embedding.setModelDiscovery("manual");
        embedding.setManualModels("[\"embedding-model\"]");
        embedding.setEnabled(true);
        embedding.setStatus(ProviderConnection.STATUS_READY);
        embedding.setRevision(1L);
        providerConnections.saveAndFlush(embedding);

        TenantContext.setUserId(fixture.ownerId());
        TenantContext.setWorkspaceId(fixture.workspaceId());
        try {
            ProviderVerificationFinalizer.Result result = finalizer.finalizeAfterVerify(embedding);
            assertFalse(result.profileUpdated());
            assertEquals("NOT_CHAT", result.reason());
        } finally {
            TenantContext.clear();
        }
        assertNull(configService.effectiveLlmProfile(
                UUID.fromString(fixture.ownerId()), UUID.fromString(fixture.workspaceId())).profile());

        Reply created = send(fixture, "POST", "/api/v1/sessions",
                "{\"agentPrincipalId\":\"" + leadId + "\",\"title\":\"must fail\"}");
        assertEquals(201, created.status(),
                "Session creation itself does not require a chat connection: " + created.body());
        Reply bound = send(fixture, "POST",
                "/api/v1/sessions/" + created.body().path("id").asText() + "/bind-defaults", null);
        assertEquals(400, bound.status(), String.valueOf(bound.body()));
        assertEquals("PROVIDER_REQUIRED", bound.body().path("code").asText(),
                "a non-chat connection must not become the default: " + bound.body());
    }

    @Test
    void verifiedPersonalDefaultPassesChatReadinessWithoutInstanceLlmHealth() throws Exception {
        Fixture fixture = fixture("finalizer-chat");
        String leadId = createLead(fixture);
        ProviderConnection connection = readyChatFixture(
                fixture, "deepseek", "deepseek-flash", "finalizer-chat");

        Reply verified = send(fixture, "POST",
                "/api/v1/provider-connections/" + connection.getId() + "/verify", null);
        assertEquals(200, verified.status(), String.valueOf(verified.body()));

        Reply created = send(fixture, "POST", "/api/v1/sessions",
                "{\"agentPrincipalId\":\"" + leadId + "\",\"title\":\"chat readiness\"}");
        assertEquals(201, created.status(), String.valueOf(created.body()));
        String sessionId = created.body().path("id").asText();
        String branchId = branchPaths.ensureRootBranchId(sessionId);
        var primary = sessionParticipantService.responderFor(UUID.fromString(sessionId), null);
        assertNotNull(primary);

        org.mockito.Mockito.when(sseEmitterManager.hasEmitter(org.mockito.ArgumentMatchers.anyString()))
                .thenReturn(true);
        org.mockito.Mockito.when(healthMonitor.getAgentHealth()).thenReturn(
                new HealthMonitor.ServiceHealth("down", 0, 0, "down", "missing_credentials",
                        "", null, null, null, null));

        Reply chat = send(fixture, "POST", "/api/v1/chat",
                "{\"sessionId\":\"" + sessionId + "\",\"branchId\":\"" + branchId
                        + "\",\"content\":\"hello\",\"toParticipantIds\":[\""
                        + primary.participantId() + "\"]}");
        assertEquals(202, chat.status(), String.valueOf(chat.body()));
        assertFalse("LLM_NOT_CONFIGURED".equals(chat.body().path("code").asText()),
                "an effective personal default must pass readiness: " + chat.body());
        String runId = chat.body().path("runId").asText();
        assertFalse(runId.isBlank(), "the accepted chat must carry a durable run id");
        ChatRun run = chatRuns.findById(UUID.fromString(runId)).orElseThrow();
        assertEquals("deepseek", run.getProvider());
        assertEquals("deepseek-flash", run.getModel());
        assertEquals(connection.getId().toString(), run.getProviderConnectionId());
    }

    private String createLead(Fixture fixture) throws Exception {
        return createAgent(fixture, "Lead");
    }

    private String createAgent(Fixture fixture, String name) throws Exception {
        Reply created = send(fixture, "POST", "/api/v1/agent-principals",
                "{\"name\":\"" + name + "\"}");
        assertEquals(201, created.status(), String.valueOf(created.body()));
        String principalId = created.body().path("principalId").asText();
        assertNotNull(principalId);
        assertEquals(200, send(fixture, "PUT",
                "/api/v1/workspaces/" + fixture.workspaceId() + "/agents/" + principalId,
                "{\"permissions\":[]}").status());
        return principalId;
    }

    private ProviderConnection readyChatFixture(
            Fixture fixture, String providerId, String model, String keyPrefix) {
        ProviderConnection connection = new ProviderConnection();
        connection.setId(UUID.randomUUID());
        connection.setOwnerType(ProviderConnection.OWNER_USER);
        connection.setOwnerId(fixture.ownerId());
        connection.setProviderId(providerId);
        connection.setConnectionKey(keyPrefix + "-" + UUID.randomUUID().toString().substring(0, 8));
        connection.setApiTypeId("openai-chat-completions");
        connection.setApiTypeVersion(1);
        connection.setLabel(keyPrefix + "-" + UUID.randomUUID().toString().substring(0, 8));
        connection.setModelDiscovery("manual");
        connection.setManualModels("[\"" + model + "\"]");
        connection.setEnabled(true);
        connection.setStatus(ProviderConnection.STATUS_READY);
        connection.setRevision(1L);
        return providerConnections.saveAndFlush(connection);
    }

    /** The verified-scope READY chat set: enabled rows whose operation is chat. */
    private List<String> readyChatProviders(Fixture fixture) {
        return providerConnections
                .findByOwnerTypeAndOwnerId(ProviderConnection.OWNER_USER, fixture.ownerId())
                .stream()
                .filter(ProviderConnection::isEnabled)
                .filter(connection -> ProviderConnection.STATUS_READY.equals(connection.getStatus()))
                .filter(connection -> "chat".equals(
                        apiInputTypes.operation(connection.getApiTypeId(), connection.getApiTypeVersion())))
                .map(ProviderConnection::getProviderId)
                .distinct()
                .sorted()
                .toList();
    }

    private ProviderConnection unverifiedChatFixture(
            Fixture fixture, String providerId, String model, String keyPrefix) {
        ProviderConnection connection = new ProviderConnection();
        connection.setId(UUID.randomUUID());
        connection.setOwnerType(ProviderConnection.OWNER_USER);
        connection.setOwnerId(fixture.ownerId());
        connection.setProviderId(providerId);
        connection.setConnectionKey(keyPrefix + "-" + UUID.randomUUID().toString().substring(0, 8));
        connection.setApiTypeId("openai-chat-completions");
        connection.setApiTypeVersion(1);
        connection.setLabel(keyPrefix + "-" + UUID.randomUUID().toString().substring(0, 8));
        connection.setModelDiscovery("manual");
        connection.setManualModels("[\"" + model + "\"]");
        connection.setEnabled(true);
        connection.setStatus(ProviderConnection.STATUS_UNVERIFIED);
        connection.setRevision(1L);
        return providerConnections.saveAndFlush(connection);
    }

    private Fixture fixture(String label) throws Exception {
        String email = label + "-" + UUID.randomUUID().toString().substring(0, 8) + "@test.com";
        var response = restClient.postForEntity(url("/api/v1/auth/register"),
                new RegisterRequest(email, TestDataFactory.PASSWORD, label), AuthResponse.class);
        assertEquals(201, response.getStatusCode().value());
        AuthResponse owner = response.getBody();
        assertNotNull(owner);
        String ownerId = owner.getUser().getId();
        String workspaceId = workspaceFixture.createOwnedWorkspace(label + " ws", ownerId)
                .getId().toString();
        return new Fixture(owner, ownerId, workspaceId);
    }

    private Reply send(Fixture fixture, String method, String path, String body) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create(url(path)))
                .header("Authorization", "Bearer " + fixture.owner().getAccessToken())
                .header("Content-Type", "application/json")
                .header("X-Workspace-Id", fixture.workspaceId())
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofString(body))
                .build();
        HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
        return new Reply(response.statusCode(), json.readTree(
                response.body() == null || response.body().isBlank() ? "{}" : response.body()));
    }

    private static String profile(ProviderConnection connection, String model) {
        return "{\"providerId\":\"" + connection.getProviderId()
                + "\",\"connectionKey\":\"" + connection.getConnectionKey()
                + "\",\"model\":\"" + model + "\"}";
    }

    private record Fixture(AuthResponse owner, String ownerId, String workspaceId) {}
    private record Reply(int status, JsonNode body) {}
}
