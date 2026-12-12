package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.AbstractIntegrationTest;
import com.cc01cc.p.xihe.cp.auth.AuthResponse;
import com.cc01cc.p.xihe.cp.auth.RegisterRequest;
import com.cc01cc.p.xihe.cp.config.ConfigService;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.provider.entity.ProviderConnection;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.integration.TestDataFactory;
import com.cc01cc.p.xihe.cp.integration.WorkspaceFixture;
import com.cc01cc.p.xihe.cp.provider.repository.ProviderConnectionRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionRepository;
import com.cc01cc.p.xihe.cp.principal.service.AgentPrincipalService;
import com.cc01cc.p.xihe.cp.chat.service.SessionService;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class SessionBindDefaultsTest extends AbstractIntegrationTest {
    private static final String FIXTURE_PROVIDER = "custom-openai-compatible";
    @Autowired private WorkspaceFixture workspaceFixture;
    @Autowired private SessionService sessionService;
    @Autowired private SessionRepository sessionRepository;
    @Autowired private ProviderConnectionRepository providerConnections;
    @Autowired private ConfigService configService;
    @Autowired private ObjectMapper json;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    @Test
    void resolveNeverAsksForAnAgentDefaultWithoutAPrincipal() {
        AgentPrincipalService principalService = mock(AgentPrincipalService.class);
        ConfigService configs = mock(ConfigService.class);
        when(configs.resolveLlmProfile(any(), any())).thenReturn(null);
        SessionProviderDefaults defaults = new SessionProviderDefaults(principalService, configs);
        CpApiException missing = assertThrows(CpApiException.class,
                () -> defaults.resolve(fixtureUserId(), fixtureWorkspaceId(), null));
        assertEquals("PROVIDER_REQUIRED", missing.getCode(),
                "an absent principal means no agent default; the profile chain is the remaining source");
        assertEquals(400, missing.getStatus().value());
        CpApiException blank = assertThrows(CpApiException.class,
                () -> defaults.resolve(fixtureUserId(), fixtureWorkspaceId(), "   "));
        assertEquals("PROVIDER_REQUIRED", blank.getCode());
        verifyNoInteractions(principalService);
    }
    @Test
    void bindDefaultsWithoutPrimaryAnswersProviderRequiredInsteadOfFiveHundred() throws Exception {
        Fixture fixture = fixture("bind-1412-bare");
        String sessionId = bareSession(fixture, "bare session without primary");
        Reply reply = bindDefaults(fixture, sessionId);
        assertEquals(400, reply.status(), "no PRIMARY must be a readable 400: " + reply.body());
        assertEquals("PROVIDER_REQUIRED", reply.body().path("code").asText(),
                "the code the UI maps to the provider guide: " + reply.body());
        assertNotEquals("INTERNAL_ERROR", reply.body().path("code").asText(),
                "the 500 regression this card fixes: " + reply.body());
        Session stored = sessionRepository.findById(UUID.fromString(sessionId)).orElseThrow();
        assertNull(stored.getModelProvider(), "a refused bind writes nothing");
        assertNull(stored.getProviderConnectionId(), "a refused bind writes nothing");
    }
    @Test
    void bindDefaultsWithoutPrimaryNeverReturnsAnUnmappedProblemCode() throws Exception {
        Fixture fixture = fixture("bind-1412-mapped");
        String sessionId = bareSession(fixture, "bare session, code mapping");
        Reply reply = bindDefaults(fixture, sessionId);
        assertNotEquals(500, reply.status(), "5xx is never an answer here: " + reply.body());
        String code = reply.body().path("code").asText();
        assertNotNull(code, "a problem document must carry a code: " + reply.body());
        assertTrue(isUiMapped(code), "unmapped code lands on BIND_FAILED: " + code);
    }
    @Test
    void bindDefaultsWithoutPrimaryAndWithoutProfileIsProviderRequired() throws Exception {
        Fixture fixture = fixture("bind-1412-no-profile");
        String sessionId = bareSession(fixture, "bare session, no profile");
        Reply reply = bindDefaults(fixture, sessionId);
        assertEquals(400, reply.status(), String.valueOf(reply.body()));
        assertEquals("PROVIDER_REQUIRED", reply.body().path("code").asText(), String.valueOf(reply.body()));
    }
    @Test
    void bindDefaultsWithoutPrimaryKeepsProfileConflictReadable() throws Exception {
        Fixture fixture = fixture("bind-1412-conflict");
        String sessionId = bareSession(fixture, "bare session, dangling profile");
        ProviderConnection connection = ChatBindingTestSupport.ensureChatConnection(
                providerConnections, "USER", fixture.ownerId(), "bind-1412-unverified-" + UUID.randomUUID());
        configService.putLayer("user", "model-config",
                Map.of("profile", "{\"providerId\":\"" + connection.getProviderId()
                        + "\",\"connectionKey\":\"" + connection.getConnectionKey()
                        + "\",\"model\":\"wire-model\"}"),
                "test", UUID.fromString(fixture.ownerId()), null);
        connection.setStatus(ProviderConnection.STATUS_UNVERIFIED);
        providerConnections.saveAndFlush(connection);
        Reply reply = bindDefaults(fixture, sessionId);
        assertEquals(409, reply.status(), String.valueOf(reply.body()));
        assertEquals("LLM_PROFILE_CONFLICT", reply.body().path("code").asText(), String.valueOf(reply.body()));
    }
    @Test
    void bindDefaultsWithoutPrimaryStillBindsWhenTheProfileResolves() throws Exception {
        Fixture fixture = fixture("bind-1412-profile-ok");
        String sessionId = bareSession(fixture, "bare session, good profile");
        ProviderConnection connection = ChatBindingTestSupport.ensureChatConnection(
                providerConnections, "USER", fixture.ownerId(), "bind-1412-" + UUID.randomUUID());
        configService.putLayer("user", "model-config",
                Map.of("profile", "{\"providerId\":\"" + connection.getProviderId()
                        + "\",\"connectionKey\":\"" + connection.getConnectionKey()
                        + "\",\"model\":\"wire-model\"}"),
                "test", UUID.fromString(fixture.ownerId()), null);
        Reply reply = bindDefaults(fixture, sessionId);
        assertEquals(200, reply.status(), String.valueOf(reply.body()));
        assertEquals(connection.getId().toString(), reply.body().path("providerConnectionId").asText(),
                "the profile's connection is persisted: " + reply.body());
        Session stored = sessionRepository.findById(UUID.fromString(sessionId)).orElseThrow();
        assertEquals(connection.getId().toString(), stored.getProviderConnectionId());
        assertEquals("wire-model", stored.getModelName());
        assertNotNull(stored.getContextTemplateId(), "the template triple is filled by the same call");
    }
    @Test
    void bindDefaultsWithAgentDefaultButNoConnectionIsProviderRequired() throws Exception {
        Fixture fixture = fixture("bind-1412-agent-noconn");
        String principalId = createAgentPrincipal(fixture, "BindAgentNoConn");
        String sessionId = sessionWithPrimary(fixture, principalId, "agent default, no connection");
        Reply reply = bindDefaults(fixture, sessionId);
        assertEquals(400, reply.status(), String.valueOf(reply.body()));
        assertEquals("PROVIDER_REQUIRED", reply.body().path("code").asText(), String.valueOf(reply.body()));
    }
    @Test
    void bindDefaultsWithTwoUsableConnectionsIsAmbiguous() throws Exception {
        Fixture fixture = fixture("bind-1412-ambiguous");
        String principalId = createAgentPrincipal(fixture, "BindAgentAmbiguous");
        String sessionId = sessionWithPrimary(fixture, principalId, "agent default, two connections");
        ChatBindingTestSupport.ensureChatConnection(providerConnections, "USER", fixture.ownerId(),
                "bind-1412-a-" + UUID.randomUUID());
        ChatBindingTestSupport.ensureChatConnection(providerConnections, "USER", fixture.ownerId(),
                "bind-1412-b-" + UUID.randomUUID());
        Reply reply = bindDefaults(fixture, sessionId);
        assertEquals(400, reply.status(), String.valueOf(reply.body()));
        assertEquals("PROVIDER_CONNECTION_AMBIGUOUS", reply.body().path("code").asText(),
                String.valueOf(reply.body()));
    }
    private record Fixture(AuthResponse owner, String ownerId, String workspaceId) {
        String token() {
            return owner.getAccessToken();
        }
    }
    private String bareSession(Fixture fixture, String title) {
        String sessionId = UUID.randomUUID().toString();
        Session created = sessionService.createWithId(sessionId, fixture.ownerId(), fixture.workspaceId(),
                title, null, null);
        assertNull(created.getProviderConnectionId(), "fixture must start unbound");
        return sessionId;
    }
    private String sessionWithPrimary(Fixture fixture, String principalId, String title) {
        String sessionId = bareSession(fixture, title);
        bindPrimaryParticipant(sessionId, principalId);
        return sessionId;
    }
    private String createAgentPrincipal(Fixture fixture, String name) throws Exception {
        Reply created = send(fixture, "POST", "/api/v1/agent-principals",
                """
                {"name":"%s","defaultModelProvider":"%s","defaultModelName":"wire-model"}"""
                        .formatted(name, FIXTURE_PROVIDER));
        assertNotNull(created.body(), created.body().toString());
        String principalId = created.body().path("principalId").asText();
        assertFalse(principalId.isBlank(), "principal create failed: " + created.body());
        assertEquals(200, send(fixture, "PUT",
                "/api/v1/workspaces/" + fixture.workspaceId() + "/agents/" + principalId,
                """
                {"permissions":[]}""").status());
        return principalId;
    }
    private Fixture fixture(String label) throws Exception {
        String email = label + "-" + UUID.randomUUID().toString().substring(0, 8) + "@test.com";
        var response = restClient.postForEntity(url("/api/v1/auth/register"),
                new RegisterRequest(email, TestDataFactory.PASSWORD, label), AuthResponse.class);
        assertEquals(201, response.getStatusCode().value());
        AuthResponse owner = response.getBody();
        assertNotNull(owner);
        String ownerId = owner.getUser().getId();
        String workspaceId = workspaceFixture.createOwnedWorkspace(label + " ws", ownerId).getId().toString();
        return new Fixture(owner, ownerId, workspaceId);
    }
    private Reply bindDefaults(Fixture fixture, String sessionId) throws Exception {
        return send(fixture, "POST", "/api/v1/sessions/" + sessionId + "/bind-defaults", null);
    }
    private Reply send(Fixture fixture, String method, String path, String body) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create(url(path)))
                .header("Authorization", "Bearer " + fixture.token())
                .header("Content-Type", "application/json")
                .header("X-Workspace-Id", fixture.workspaceId())
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofString(body))
                .build();
        HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
        return new Reply(response.statusCode(), json.readTree(
                response.body() == null || response.body().isBlank() ? "{}" : response.body()));
    }
    private static boolean isUiMapped(String code) {
        return "PROVIDER_REQUIRED".equals(code)
                || "PROVIDER_CONNECTION_AMBIGUOUS".equals(code)
                || "LLM_PROFILE_CONFLICT".equals(code);
    }
    private record Reply(int status, JsonNode body) {
    }
    private static String fixtureUserId() {
        return "11111111-1111-4111-8111-111111111111";
    }
    private static String fixtureWorkspaceId() {
        return "22222222-2222-4222-8222-222222222222";
    }
}
