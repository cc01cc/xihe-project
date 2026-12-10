package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.AbstractIntegrationTest;
import com.cc01cc.p.xihe.cp.auth.AuthResponse;
import com.cc01cc.p.xihe.cp.auth.RegisterRequest;
import com.cc01cc.p.xihe.cp.chat.entity.SessionParticipant;
import com.cc01cc.p.xihe.cp.integration.TestDataFactory;
import com.cc01cc.p.xihe.cp.integration.WorkspaceFixture;
import com.cc01cc.p.xihe.cp.chat.repository.ChatRunRepository;
import com.cc01cc.p.xihe.cp.provider.repository.ProviderConnectionRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionParticipantRepository;
import com.cc01cc.p.xihe.cp.chat.service.BranchPathService;
import com.cc01cc.p.xihe.cp.chat.service.SessionService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * task-2197: creating a Session with an Agent seeds one ordinary MEMBER row carrying the {@code to}
 * delivery flag, plus its cursor. The human owner is derived from {@code sessions.user_id}; no OWNER
 * or PRIMARY participant row is persisted.
 */
class SessionDefaultToParticipantTest extends AbstractIntegrationTest {

    @Autowired private WorkspaceFixture workspaceFixture;
    @Autowired private ObjectMapper json;
    @Autowired private SessionService sessionService;
    @Autowired private ChatSubmissionService chatSubmissionService;
    @Autowired private BranchPathService branchPathService;
    @Autowired private ProviderConnectionRepository providerConnections;
    @Autowired private SessionParticipantRepository participants;
    @Autowired private ChatRunRepository chatRuns;

    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5)).build();
    private String ownerToken;
    private String ownerId;
    private String workspaceId;
    private String principalId;
    private com.cc01cc.p.xihe.cp.provider.entity.ProviderConnection binding;
    private String bindingFields;

    @BeforeEach
    void fixture() {
        AuthResponse owner = register("p623-default-to");
        ownerToken = owner.getAccessToken();
        ownerId = owner.getUser().getId();
        workspaceId = workspaceFixture.createOwnedWorkspace("P623 default TO ws", ownerId)
                .getId().toString();

        JsonNode created = send(ownerToken, "POST", "/api/v1/agent-principals",
                """
                {"name":"DefaultToAgent"}""").body();
        principalId = created.path("principalId").asText();
        assertEquals(200, send(ownerToken, "PUT",
                "/api/v1/workspaces/" + workspaceId + "/agents/" + principalId,
                """
                {"permissions":[]}""").status());

        binding = ChatBindingTestSupport.ensureChatConnection(providerConnections, "USER", ownerId,
                "p623-default-to-" + UUID.randomUUID().toString().substring(0, 8));
        bindingFields = ",\"modelProvider\":\"%s\",\"modelName\":\"gpt-test\",\"providerConnectionId\":\"%s\""
                .formatted(binding.getProviderId(), binding.getId());
    }

    @Test
    void creatingAnAgentSessionSeedsTheDefaultToMemberAndItsCursor() {
        JsonNode session = send(ownerToken, "POST", "/api/v1/sessions",
                """
                {"agentPrincipalId":"%s"%s}""".formatted(principalId, bindingFields)).body();
        String sessionId = session.path("id").asText();

        JsonNode list = send(ownerToken, "GET",
                "/api/v1/sessions/" + sessionId + "/participants", null).body();
        JsonNode roster = list.path("participants");
        assertEquals(1, roster.size(),
                "only the Agent row: the human owner is derived, never persisted: " + list);
        JsonNode agent = roster.get(0);
        assertEquals("MEMBER", agent.path("role").asText());
        assertEquals("AGENT", agent.path("principalKind").asText());
        assertEquals(principalId, agent.path("principalId").asText());
        assertEquals(10, agent.path("orderIndex").asInt(), "R4: the first row sits at 10");
        assertEquals("ALL_MESSAGES", agent.path("wakePolicy").asText(), "R3 default");
        assertEquals("ALWAYS", agent.path("respondPolicy").asText(), "R3 default");
        assertTrue(containsTo(agent), "the created Agent is the default TO: " + agent);

        JsonNode cursor = agent.path("readCursor");
        assertFalse(cursor.isNull(), "the default TO member comes with a cursor row: " + agent);
        assertEquals(0, cursor.path("lastReadEventSeq").asLong());
        assertEquals(0, cursor.path("mentionCount").asInt());
    }

    @Test
    void theDefaultToMemberIsEditableAndTheRetiredRoleIsRejected() {
        String sessionId = send(ownerToken, "POST", "/api/v1/sessions",
                """
                {"agentPrincipalId":"%s"%s}""".formatted(principalId, bindingFields))
                .body().path("id").asText();
        String rowId = send(ownerToken, "GET",
                "/api/v1/sessions/" + sessionId + "/participants", null)
                .body().path("participants").get(0).path("participantId").asText();

        Reply patched = send(ownerToken, "PATCH",
                "/api/v1/sessions/" + sessionId + "/participants/" + rowId,
                """
                {"wakePolicy":"MENTION"}""");
        assertEquals(200, patched.status(), patched.body().toString());
        assertEquals("MENTION", patched.body().path("wakePolicy").asText());

        Reply retiredRole = send(ownerToken, "PATCH",
                "/api/v1/sessions/" + sessionId + "/participants/" + rowId,
                """
                {"role":"PRIMARY"}""");
        assertEquals(400, retiredRole.status(), retiredRole.body().toString());
        assertEquals("PARTICIPANT_INVALID_ROLE", retiredRole.body().path("code").asText());

        Reply removed = send(ownerToken, "DELETE",
                "/api/v1/sessions/" + sessionId + "/participants/" + rowId, null);
        assertEquals(204, removed.status(), removed.body().toString());
    }

    @Test
    void aPrincipalNullPlaceholderGetsNoParticipant() {
        String sessionId = UUID.randomUUID().toString();
        sessionService.createWithId(sessionId, ownerId, workspaceId, "Placeholder", null, null);

        JsonNode roster = send(ownerToken, "GET",
                "/api/v1/sessions/" + sessionId + "/participants", null)
                .body().path("participants");
        assertEquals(0, roster.size(), "no fabricated participant: " + roster);
    }

    @Test
    void seedingsAreIdempotent() {
        String sessionId = send(ownerToken, "POST", "/api/v1/sessions",
                """
                {"agentPrincipalId":"%s"%s}""".formatted(principalId, bindingFields))
                .body().path("id").asText();

        sessionService.createAgentSession(ownerId, workspaceId, "second",
                binding.getProviderId(), "gpt-test", binding.getId().toString(), principalId);

        JsonNode roster = send(ownerToken, "GET",
                "/api/v1/sessions/" + sessionId + "/participants", null)
                .body().path("participants");
        assertEquals(1, roster.size(), "re-seeding is a no-op: " + roster);
    }

    @Test
    void explicitEmptyToMessageOnlyKeepsTheStoredDefaultTo() {
        String sessionId = createAgentSession();
        JsonNode before = participantsOf(sessionId);
        assertEquals(1, before.size());
        assertTrue(containsTo(before.get(0)), "fixture starts with a default TO: " + before);

        Reply sent = send(ownerToken, "POST", "/api/v1/chat",
                chatBody(sessionId, "record only", "[]"));
        assertEquals(202, sent.status(), sent.body().toString());
        assertEquals("message_only", sent.body().path("status").asText());
        assertTrue(sent.body().path("runId").isNull());
        assertFalse(chatRuns.existsBySessionId(sessionId),
                "message-only must not create a Run");

        JsonNode reloaded = participantsOf(sessionId);
        assertEquals(1, reloaded.size());
        assertTrue(containsTo(reloaded.get(0)),
                "an explicit empty TO must not erase the stored default: " + reloaded);
    }

    @Test
    void explicitDefaultClearStillClearsAndMessageOnlyDoesNotRecreateIt() {
        String sessionId = createAgentSession();
        String rowId = participantsOf(sessionId).get(0).path("participantId").asText();

        Reply cleared = send(ownerToken, "PATCH",
                "/api/v1/sessions/" + sessionId + "/participants/" + rowId,
                """
                {"deliveryDefaults":[]}""");
        assertEquals(200, cleared.status(), cleared.body().toString());
        assertFalse(containsTo(cleared.body()), "explicit clear must remove the to flag");

        Reply sent = send(ownerToken, "POST", "/api/v1/chat",
                chatBody(sessionId, "record only after clear", "[]"));
        assertEquals(202, sent.status(), sent.body().toString());
        assertEquals("message_only", sent.body().path("status").asText());

        JsonNode reloaded = participantsOf(sessionId);
        assertFalse(containsTo(reloaded.get(0)),
                "message-only must not re-create an explicitly cleared default: " + reloaded);
        assertFalse(chatRuns.existsBySessionId(sessionId));
    }

    @Test
    void messageOnlyWithoutAnyDefaultLeavesTheRosterEmpty() {
        String sessionId = UUID.randomUUID().toString();
        sessionService.createWithId(sessionId, ownerId, workspaceId, "No default TO", null, null);
        assertEquals(0, participantsOf(sessionId).size());

        Reply sent = send(ownerToken, "POST", "/api/v1/chat",
                """
                {"sessionId":"%s","branchId":"%s","content":"no default either",
                 "toParticipantIds":[]}"""
                        .formatted(sessionId,
                                branchPathService.ensureRootBranchId(sessionId)));
        assertEquals(202, sent.status(), sent.body().toString());
        assertEquals("message_only", sent.body().path("status").asText());
        assertEquals(0, participantsOf(sessionId).size(),
                "a message-only send must never fabricate a default TO");
        assertFalse(chatRuns.existsBySessionId(sessionId));
    }

    @Test
    void aRunRecordsItsDefaultToResponderAndAHumanResponderIsNotStamped() {
        com.cc01cc.p.xihe.cp.provider.entity.ProviderConnection connection =
                ChatBindingTestSupport.ensureChatConnection(providerConnections,
                        "USER", ownerId, "r1-" + UUID.randomUUID().toString().substring(0, 8));
        var session = sessionService.createAgentSession(ownerId, workspaceId, "R1 session",
                connection.getProviderId(), "gpt-test", connection.getId().toString(), principalId);

        AuthResponse guest = register("p623-guest");
        UUID guestId = UUID.fromString(guest.getUser().getId());
        SessionParticipant human = new SessionParticipant(session.getId(),
                SessionParticipant.KIND_HUMAN, guestId, SessionParticipant.ROLE_MEMBER, 20,
                SessionParticipant.WAKE_MENTION, SessionParticipant.RESPOND_WHEN_MENTIONED);
        human = participants.saveAndFlush(human);

        String branchId = branchPathService.ensureRootBranchId(session.getId().toString());
        var defaultAnswered = chatSubmissionService.create(UUID.randomUUID().toString(),
                session.getId().toString(), ownerId, workspaceId, branchId, "idem-r1-a",
                "a".repeat(64), connection.getProviderId(), "gpt-test", "none",
                connection.getId().toString(), connection.getRevision(), "lease-r1", "req-r1-a",
                "hi", null, java.util.List.of(), null);
        defaultAnswered.run().setStatus("succeeded");
        chatRuns.saveAndFlush(defaultAnswered.run());

        var humanAnswered = chatSubmissionService.create(UUID.randomUUID().toString(),
                session.getId().toString(), ownerId, workspaceId, branchId, "idem-r1-b",
                "b".repeat(64), connection.getProviderId(), "gpt-test", "none",
                connection.getId().toString(), connection.getRevision(), "lease-r1", "req-r1-b",
                "hi", null, java.util.List.of(), human.getId().toString());

        assertEquals(principalId, defaultAnswered.run().getAgentPrincipalId().toString(),
                "without an explicit participant the default TO Agent answers");
        assertNull(humanAnswered.run().getAgentPrincipalId(),
                "a HUMAN responder keeps the agent-only run column NULL");
    }

    @Test
    void theSessionListProjectsTheChatBindingFields() {
        String sessionId = send(ownerToken, "POST", "/api/v1/sessions",
                """
                {"agentPrincipalId":"%s"%s}""".formatted(principalId, bindingFields))
                .body().path("id").asText();

        JsonNode single = send(ownerToken, "GET", "/api/v1/sessions/" + sessionId, null).body();
        JsonNode rows = send(ownerToken, "GET", "/api/v1/sessions", null).body().path("sessions");
        JsonNode row = null;
        for (JsonNode candidate : rows) {
            if (sessionId.equals(candidate.path("id").asText())) {
                row = candidate;
                break;
            }
        }
        assertNotNull(row, "list must contain the created session: " + rows);
        for (String field : java.util.List.of("providerConnectionId", "modelProvider", "modelName")) {
            assertFalse(row.path(field).isMissingNode() || row.path(field).isNull(),
                    "BL-270: list projection must carry " + field + ": " + row);
            assertEquals(single.path(field), row.path(field),
                    "BL-270: list projection must match the single GET for " + field);
        }
    }

    @Test
    void detailAndListProjectTheOwnerWithoutAnOwnerParticipantRow() {
        String sessionId = send(ownerToken, "POST", "/api/v1/sessions",
                """
                {"agentPrincipalId":"%s"%s}""".formatted(principalId, bindingFields))
                .body().path("id").asText();

        JsonNode single = send(ownerToken, "GET", "/api/v1/sessions/" + sessionId, null).body();
        assertEquals(ownerId, single.path("ownerUserId").asText(),
                "detail must project sessions.user_id as ownerUserId");

        JsonNode rows = send(ownerToken, "GET", "/api/v1/sessions", null).body().path("sessions");
        JsonNode row = null;
        for (JsonNode candidate : rows) {
            if (sessionId.equals(candidate.path("id").asText())) {
                row = candidate;
                break;
            }
        }
        assertNotNull(row, "list must contain the created session: " + rows);
        assertEquals(ownerId, row.path("ownerUserId").asText(),
                "list must project the same ownerUserId as the detail view");

        JsonNode roster = send(ownerToken, "GET",
                "/api/v1/sessions/" + sessionId + "/participants", null).body().path("participants");
        for (JsonNode participant : roster) {
            assertFalse("OWNER".equals(participant.path("role").asText()),
                    "owner must never be persisted as a participant row: " + participant);
        }
    }

    private static boolean containsTo(JsonNode participant) {
        for (JsonNode flag : participant.path("deliveryDefaults")) {
            if (SessionParticipant.DELIVERY_TO.equals(flag.asText())) {
                return true;
            }
        }
        return false;
    }

    private String createAgentSession() {
        return send(ownerToken, "POST", "/api/v1/sessions",
                """
                {"agentPrincipalId":"%s"%s}""".formatted(principalId, bindingFields))
                .body().path("id").asText();
    }

    private JsonNode participantsOf(String sessionId) {
        return send(ownerToken, "GET",
                "/api/v1/sessions/" + sessionId + "/participants", null)
                .body().path("participants");
    }

    private String chatBody(String sessionId, String content, String toParticipantIds) {
        return """
                {"sessionId":"%s","branchId":"%s","content":"%s","toParticipantIds":%s}"""
                .formatted(sessionId, branchPathService.ensureRootBranchId(sessionId),
                        content, toParticipantIds);
    }

    private AuthResponse register(String label) {
        var response = restClient.postForEntity(url("/api/v1/auth/register"),
                new RegisterRequest(label + "-" + UUID.randomUUID() + "@test.com",
                        TestDataFactory.PASSWORD, label), AuthResponse.class);
        assertEquals(201, response.getStatusCode().value());
        assertNotNull(response.getBody());
        return response.getBody();
    }

    private Reply send(String token, String method, String path, String body) {
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create(url(path)))
                    .header("Authorization", "Bearer " + token)
                    .header("Content-Type", "application/json")
                    .header("X-Workspace-Id", workspaceId)
                    .method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                            : HttpRequest.BodyPublishers.ofString(body))
                    .build();
            HttpResponse<String> response = http.send(request,
                    HttpResponse.BodyHandlers.ofString());
            return new Reply(response.statusCode(), json.readTree(
                    response.body() == null || response.body().isBlank() ? "{}" : response.body()));
        } catch (java.io.IOException | InterruptedException e) {
            throw new IllegalStateException("HTTP " + method + " " + path + " failed", e);
        }
    }

    private record Reply(int status, JsonNode body) {
    }
}
