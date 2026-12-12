package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.AbstractIntegrationTest;
import com.cc01cc.p.xihe.cp.auth.AuthResponse;
import com.cc01cc.p.xihe.cp.auth.RegisterRequest;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.integration.TestDataFactory;
import com.cc01cc.p.xihe.cp.integration.WorkspaceFixture;
import com.cc01cc.p.xihe.cp.provider.entity.ProviderConnection;
import com.cc01cc.p.xihe.cp.chat.repository.ChatRunRepository;
import com.cc01cc.p.xihe.cp.provider.repository.ProviderConnectionRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionBranchRepository;
import com.cc01cc.p.xihe.cp.config.ConfigService;
import com.cc01cc.p.xihe.cp.chat.service.SessionParticipantService;
import com.cc01cc.p.xihe.cp.chat.repository.SessionRepository;
import org.springframework.data.domain.Pageable;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WorkspaceLessSessionCreationIntegrationTest extends AbstractIntegrationTest {
    @Autowired private WorkspaceFixture workspaceFixture;
    @Autowired private ObjectMapper json;
    @Autowired private SessionRepository sessions;
    @Autowired private ChatRunRepository chatRuns;
    @Autowired private SessionBranchRepository branches;
    @Autowired private ChatSubmissionService chatSubmissionService;
    @Autowired private ChatController chatController;
    @Autowired private ProviderConnectionRepository providerConnections;
    @Autowired private ConfigService configService;
    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5)).build();
    private String token;
    private String userId;
    private String workspaceId;
    private String otherWorkspaceId;
    private String principalId;
    private String connectionId;
    private String providerId;
    @BeforeEach
    void fixture() {
        AuthResponse owner = register("wsless-owner");
        token = owner.getAccessToken();
        userId = owner.getUser().getId();
        workspaceId = workspaceFixture.createOwnedWorkspace("wsless ws", userId).getId().toString();
        otherWorkspaceId = workspaceFixture.createOwnedWorkspace("wsless other", userId).getId().toString();
        JsonNode principal = send(workspaceId, "POST", "/api/v1/agent-principals",
                """
                {"name":"WslessAgent"}""").body();
        principalId = principal.path("principalId").asText();
        assertEquals(200, send(workspaceId, "PUT",
                "/api/v1/workspaces/" + workspaceId + "/agents/" + principalId,
                "{\"permissions\":[]}").status(), "fixture must bind the principal to the workspace");
        assertEquals(200, send(workspaceId, "PUT",
                "/api/v1/workspaces/" + otherWorkspaceId + "/agents/" + principalId,
                "{\"permissions\":[]}").status(), "fixture must bind the principal to the second workspace");
        var binding = ChatBindingTestSupport.ensureChatConnection(
                providerConnections, "USER", userId, "wsless-" + UUID.randomUUID().toString().substring(0, 8));
        connectionId = binding.getId().toString();
        providerId = binding.getProviderId();
    }
    @Test
    void noWorkspaceSurfaceCreatesAWorkspaceLessSession() {
        Reply created = send(null, "POST", "/api/v1/sessions", body(null));
        assertEquals(201, created.status(), created.body().toString());
        String sessionId = created.body().path("id").asText();
        assertTrue(created.body().path("workspaceId").isNull() || created.body().path("workspaceId").isMissingNode(),
                "workspaceless Session must expose workspaceId=null: " + created.body());
        Session row = sessions.findById(UUID.fromString(sessionId)).orElseThrow();
        assertNull(row.getWorkspaceId(), "D-678: no interceptor fallback may assign a workspace");
        assertEquals(userId, row.getUserId());
    }
    @Test
    void explicitHeaderStillCreatesAWorkspaceSession() {
        Reply created = send(workspaceId, "POST", "/api/v1/sessions", body(null));
        assertEquals(201, created.status(), created.body().toString());
        String sessionId = created.body().path("id").asText();
        assertEquals(workspaceId, sessions.findById(UUID.fromString(sessionId)).orElseThrow().getWorkspaceId(),
                "the existing header surface must be byte-identical");
    }
    @Test
    void explicitBodyWorkspaceIdIsAnExplicitWorkspaceSurface() {
        Reply created = send(null, "POST", "/api/v1/sessions", body(otherWorkspaceId));
        assertEquals(201, created.status(), created.body().toString());
        String sessionId = created.body().path("id").asText();
        assertEquals(otherWorkspaceId, sessions.findById(UUID.fromString(sessionId)).orElseThrow().getWorkspaceId(),
                "body workspaceId is explicit: it wins and is membership/write-role checked");
    }
    @Test
    void explicitNullBodyWithHeaderKeepsTheHeaderWorkspace() {
        String payload = """
                {"agentPrincipalId":"%s","title":"t","workspaceId":null,"modelProvider":"%s",
                "modelName":"gpt-test","providerConnectionId":"%s"}"""
                .formatted(principalId, providerId, connectionId);
        Reply created = send(workspaceId, "POST", "/api/v1/sessions", payload);
        assertEquals(201, created.status(), created.body().toString());
        String sessionId = created.body().path("id").asText();
        assertEquals(workspaceId, sessions.findById(UUID.fromString(sessionId)).orElseThrow().getWorkspaceId());
    }
    @Test
    void workspaceLessChatDoorRejectsWorkspaceOnlyFeatures() throws Exception {
        String sessionId = createWorkspaceless();
        String branchId = rootBranch(sessionId);
        Reply attachments = send(null, "POST", "/api/v1/chat",
                """
                {"sessionId":"%s","branchId":"%s","content":"hi","toolMode":"none",
                "attachments":["%s"]}"""
                        .formatted(sessionId, branchId, UUID.randomUUID()));
        assertEquals(400, attachments.status(), attachments.body().toString());
        assertEquals("WORKSPACE_LESS_FEATURE_FORBIDDEN", attachments.body().path("code").asText());
        assertTrue(chatRuns.findBySessionIdOrderByCreatedAtDescIdDesc(sessionId, Pageable.ofSize(10)).isEmpty());
        String peerUserId = register("wsless-peer").getUser().getId();
        Reply joined = send(null, "POST", "/api/v1/sessions/" + sessionId + "/participants",
                """
                {"principalKind":"HUMAN","principalId":"%s"}""".formatted(peerUserId));
        assertEquals(201, joined.status(), joined.body().toString());
        String humanParticipantId = joined.body().path("participantId").asText();
        Reply joinedSelf = send(null, "POST", "/api/v1/sessions/" + sessionId + "/participants",
                """
                {"principalKind":"HUMAN","principalId":"%s"}""".formatted(userId));
        assertEquals(409, joinedSelf.status(),
                "the owner is already a participant; a duplicate row is refused: " + joinedSelf.body());
        try (java.io.InputStream stream = subscribe(sessionId, "").body()) {
            Reply fanout = send(null, "POST", "/api/v1/chat",
                    """
                    {"sessionId":"%s","branchId":"%s","content":"hi","toolMode":"none",
                    "toParticipantIds":["%s"]}"""
                            .formatted(sessionId, branchId, humanParticipantId));
            assertTrue(fanout.status() == 202 || fanout.status() == 503
                            || fanout.status() == 409,
                    "task-65: a HUMAN TO target is not refused by the TO gate: " + fanout.body());
            assertNotEquals("INVALID_REQUEST", fanout.body().path("code").asText(),
                    "task-65: the TO gate no longer refuses a HUMAN target: " + fanout.body());
            assertNotEquals("TO_TARGET_NOT_DELIVERABLE", fanout.body().path("code").asText(),
                    "task-65: deliverability of a HUMAN target is no longer the refusal: " + fanout.body());
        }
    }
    @Test
    void workspaceLessChatDoorAcceptsCcObservers() throws Exception {
        String sessionId = createWorkspaceless();
        String branchId = rootBranch(sessionId);
        String defaultToId = defaultToParticipantId(sessionId);
        try (java.io.InputStream stream = subscribe(sessionId, "").body()) {
            Reply cc = send(null, "POST", "/api/v1/chat",
                    """
                    {"sessionId":"%s","branchId":"%s","content":"hi","toolMode":"none",
                    "toParticipantIds":[],"cc":["%s"]}"""
                            .formatted(sessionId, branchId, defaultToId));
            assertTrue(cc.status() == 202 || cc.status() == 503,
                    "D-1438: cc is admitted past the workspace-less gate: " + cc.body());
            assertNotEquals("WORKSPACE_LESS_FEATURE_FORBIDDEN", cc.body().path("code").asText(),
                    "D-1438: cc must not be refused as a workspace-less-only feature: " + cc.body());
        }
    }
    private HttpResponse<java.io.InputStream> subscribe(String sessionId, String extraQuery)
            throws Exception {
        URI uri = URI.create(url("/api/v1/events?sessionId=" + sessionId + extraQuery));
        HttpRequest request = HttpRequest.newBuilder(uri)
                .header("Authorization", "Bearer " + token)
                .timeout(Duration.ofSeconds(5))
                .GET()
                .build();
        return http.send(request, HttpResponse.BodyHandlers.ofInputStream());
    }
    @Test
    void workspaceLessSessionAllowsADeclaredParticipantViewOnTheEventStream() throws Exception {
        String sessionId = createWorkspaceless();
        String defaultToId = defaultToParticipantId(sessionId);
        HttpResponse<java.io.InputStream> response =
                subscribe(sessionId, "&asParticipantId=" + defaultToId);
        assertEquals(200, response.statusCode(),
                "D-1438: a declared participant view needs the participant gate, not a workspace");
        try (java.io.InputStream stream = response.body()) {
            String head = new String(stream.readNBytes(64),
                    java.nio.charset.StandardCharsets.UTF_8);
            assertTrue(head.contains("connected"),
                    "the stream must open with the connected event, got: " + head);
        }
    }
    @Test
    void workspaceLessSessionSeedsTheConfiguredRosterAndSkipsAStalePrincipal() {
        String peerUserId = register("wsless-roster-peer").getUser().getId();
        String stalePrincipal = UUID.randomUUID().toString();
        String configured = """
                [{"principalKind":"HUMAN","principalId":"%s","role":"MEMBER",
                  "wakePolicy":"MENTION","respondPolicy":"WHEN_MENTIONED","deliveryDefaults":["cc"]},
                 {"principalKind":"HUMAN","principalId":"%s"}]"""
                .formatted(peerUserId, stalePrincipal);
        configService.putLayer("user", "agent-config",
                Map.of("defaultParticipants", configured), "test", UUID.fromString(userId), null);
        String sessionId = createWorkspaceless();
        List<String> humanIds = new ArrayList<>();
        for (JsonNode participant : send(null, "GET",
                "/api/v1/sessions/" + sessionId + "/participants", null).body().path("participants")) {
            if ("HUMAN".equals(participant.path("principalKind").asText())) {
                humanIds.add(participant.path("principalId").asText());
            }
        }
        assertEquals(List.of(peerUserId), humanIds,
                "the configured human is seeded; a stale principal is skipped");
        List<Integer> orderIndexes = new java.util.ArrayList<>();
        for (JsonNode participant : send(null, "GET",
                "/api/v1/sessions/" + sessionId + "/participants", null).body().path("participants")) {
            orderIndexes.add(participant.path("orderIndex").asInt());
        }
        assertEquals(orderIndexes.size(), new java.util.HashSet<>(orderIndexes).size(),
                "participant order indexes must stay unique: " + orderIndexes);
    }
    @Test
    void workspaceLessGuardUsesTheSharedMutedDefaultAndHonorsAnExplicitPolicy() {
        JsonNode guard = send(workspaceId, "POST", "/api/v1/agent-principals",
                """
                {"name":"WslessGuard"}""").body();
        String guardId = guard.path("principalId").asText();
        String configured = """
                [{"principalKind":"AGENT","principalId":"%s","role":"GUARD"}]"""
                .formatted(guardId);
        configService.putLayer("user", "agent-config",
                Map.of("defaultParticipants", configured), "test", UUID.fromString(userId), null);
        String defaultSession = createWorkspaceless();
        JsonNode defaultGuard = participantForPrincipal(defaultSession, guardId);
        assertEquals("GUARD", defaultGuard.path("role").asText());
        assertEquals("MUTED", defaultGuard.path("respondPolicy").asText(),
                "a GUARD without an explicit respondPolicy must use the shared MUTED default");
        String explicit = """
                [{"principalKind":"AGENT","principalId":"%s","role":"GUARD",
                  "respondPolicy":"WHEN_MENTIONED"}]"""
                .formatted(guardId);
        configService.putLayer("user", "agent-config",
                Map.of("defaultParticipants", explicit), "test", UUID.fromString(userId), null);
        String explicitSession = createWorkspaceless();
        assertEquals("WHEN_MENTIONED",
                participantForPrincipal(explicitSession, guardId).path("respondPolicy").asText(),
                "an explicit GUARD policy still overrides the default");
    }
    private JsonNode participantForPrincipal(String sessionId, String principalId) {
        for (JsonNode participant : send(null, "GET",
                "/api/v1/sessions/" + sessionId + "/participants", null).body().path("participants")) {
            if (principalId.equals(participant.path("principalId").asText())) {
                return participant;
            }
        }
        throw new AssertionError("participant not found for principal " + principalId);
    }
    private String defaultToParticipantId(String sessionId) {
        JsonNode participants = send(null, "GET",
                "/api/v1/sessions/" + sessionId + "/participants", null).body().path("participants");
        String defaultToId = null;
        int defaultToCount = 0;
        for (JsonNode participant : participants) {
            for (JsonNode flag : participant.path("deliveryDefaults")) {
                if ("to".equals(flag.asText())) {
                    defaultToCount++;
                    defaultToId = participant.path("participantId").asText();
                }
            }
        }
        assertEquals(1, defaultToCount, participants.toString());
        return defaultToId;
    }
    private String participantIdForPrincipal(String sessionId, String principalId) {
        for (JsonNode participant : send(null, "GET",
                "/api/v1/sessions/" + sessionId + "/participants", null).body().path("participants")) {
            if (principalId.equals(participant.path("principalId").asText())) {
                return participant.path("participantId").asText();
            }
        }
        throw new AssertionError("participant not found for principal " + principalId);
    }
    private String body(String workspaceIdValue) {
        String workspaceField = workspaceIdValue == null ? "" : ",\"workspaceId\":\"" + workspaceIdValue + "\"";
        return """
                {"agentPrincipalId":"%s","title":"wsless","modelProvider":"%s",
                "modelName":"gpt-test","providerConnectionId":"%s"%s}"""
                .formatted(principalId, providerId, connectionId, workspaceField);
    }
    @Test
    void workspaceLessAdmissionFailsClosedAtWorkingRootRequired() {
        String sessionId = createWorkspaceless();
        String branchId = rootBranch(sessionId);
        Session row = sessions.findById(UUID.fromString(sessionId)).orElseThrow();
        ProviderConnection connection = providerConnections.findById(UUID.fromString(connectionId)).orElseThrow();
        var refused = assertThrows(com.cc01cc.p.xihe.cp.config.CpApiException.class,
                () -> chatSubmissionService.create(
                        UUID.randomUUID().toString(), sessionId, userId, null, branchId,
                        UUID.randomUUID().toString(), "a".repeat(64), providerId, "gpt-test", "none",
                        connectionId, connection.getRevision(), null, "req-wsless", "hi", null,
                        List.of(), null, null));
        assertEquals("WORKING_ROOT_REQUIRED", refused.getCode());
        assertNull(row.getWorkspaceId(), "the session row itself remains workspace-less");
    }
    @Test
    void workspaceLessLeaseCapIsAnExplicitEmptyArray() {
        tools.jackson.databind.JsonNode cap = chatController.leaseCapFor(
                new SessionParticipantService.Responder(UUID.randomUUID(), "AGENT", UUID.randomUUID()), null,
                UUID.randomUUID().toString());
        assertTrue(cap.isArray(), "D-697: the cap is an array, not null");
        assertEquals(0, cap.size(), "D-697: explicit zero capability (never uncapped)");
    }
    private String createWorkspaceless() {
        Reply created = send(null, "POST", "/api/v1/sessions", body(null));
        assertEquals(201, created.status(), created.body().toString());
        return created.body().path("id").asText();
    }
    private String rootBranch(String sessionId) {
        return branches.findBySessionIdAndParentBranchIdIsNull(sessionId).orElseThrow()
                .getId().toString();
    }
    private AuthResponse register(String label) {
        var response = restClient.postForEntity(url("/api/v1/auth/register"),
                new RegisterRequest(label + "-" + UUID.randomUUID() + "@test.com",
                        TestDataFactory.PASSWORD, label), AuthResponse.class);
        assertEquals(201, response.getStatusCode().value());
        assertNotNull(response.getBody());
        return response.getBody();
    }
    private Reply send(String workspaceHeader, String method, String path, String body) {
        try {
            HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url(path)))
                    .header("Authorization", "Bearer " + token)
                    .header("Content-Type", "application/json");
            if (workspaceHeader != null) {
                builder.header("X-Workspace-Id", workspaceHeader);
            }
            HttpRequest request = builder.method(method, body == null
                            ? HttpRequest.BodyPublishers.noBody()
                            : HttpRequest.BodyPublishers.ofString(body))
                    .build();
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
            return new Reply(response.statusCode(), json.readTree(
                    response.body() == null || response.body().isBlank() ? "{}" : response.body()));
        } catch (java.io.IOException | InterruptedException e) {
            throw new IllegalStateException("HTTP " + method + " " + path + " failed", e);
        }
    }
    private record Reply(int status, JsonNode body) {}
}
