package com.cc01cc.p.xihe.cp.chat.service;

import com.cc01cc.p.xihe.cp.support.TestAgentPrincipals;
import com.cc01cc.p.xihe.cp.AbstractReusableIntegrationTest;
import com.cc01cc.p.xihe.cp.auth.AuthResponse;
import com.cc01cc.p.xihe.cp.auth.RegisterRequest;
import com.cc01cc.p.xihe.cp.context.service.EventStoreService;
import com.cc01cc.p.xihe.cp.principal.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.chat.entity.SessionParticipant;
import com.cc01cc.p.xihe.cp.chat.entity.SessionParticipantCursor;
import com.cc01cc.p.xihe.cp.integration.TestDataFactory;
import com.cc01cc.p.xihe.cp.integration.WorkspaceFixture;
import com.cc01cc.p.xihe.cp.principal.repository.AgentPrincipalRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionParticipantCursorRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionParticipantRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionRepository;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SessionParticipantUnreadAggregationIntegrationTest extends AbstractReusableIntegrationTest {
    @Autowired private WorkspaceFixture workspaceFixture;
    @Autowired private SessionRepository sessions;
    @Autowired private SessionParticipantRepository participants;
    @Autowired private SessionParticipantCursorRepository cursors;
    @Autowired private AgentPrincipalRepository principals;
    @Autowired private EventStoreService events;
    @Autowired private SessionParticipantService service;
    @Autowired private ObjectMapper json;
    private String ownerId;
    private String workspaceId;
    private String sessionId;
    @BeforeEach
    void fixture() {
        AuthResponse owner = register("p670-unread");
        ownerId = owner.getUser().getId();
        workspaceId = workspaceFixture.createOwnedWorkspace("P670 unread ws", ownerId).getId().toString();
        AgentPrincipal principal = TestAgentPrincipals.newUserAgentPrincipal(UUID.fromString(ownerId));
        principal.setName("P670 agent");
        principal.setCreatedByUserId(ownerId);
        principal = principals.saveAndFlush(principal);
        Session session = new Session();
        session.setId(UUID.randomUUID());
        session.setWorkspaceId(workspaceId);
        session.setUserId(ownerId);
        session.setTitle("P670 unread session");
        sessionId = sessions.saveAndFlush(session).getId().toString();
    }
    @Test
    void unreadMentionsAreAggregatedInPostgres_withTheSameSemanticsAsTheJavaFallback() {
        assertTrue(service.usesSqlUnreadAggregation(),
                "the PostgreSQL integration lane must take the SQL aggregation path");
        SessionParticipant counted = participants.saveAndFlush(new SessionParticipant(
                UUID.fromString(sessionId), SessionParticipant.KIND_AGENT, UUID.randomUUID(),
                SessionParticipant.ROLE_MEMBER, 10, SessionParticipant.WAKE_MENTION,
                SessionParticipant.RESPOND_WHEN_MENTIONED));
        SessionParticipant withoutCursor = participants.saveAndFlush(new SessionParticipant(
                UUID.fromString(sessionId), SessionParticipant.KIND_AGENT, UUID.randomUUID(),
                SessionParticipant.ROLE_MEMBER, 20, SessionParticipant.WAKE_MENTION,
                SessionParticipant.RESPOND_WHEN_MENTIONED));
        long firstNotify = appendNotify(counted.getId(), 1L);
        cursors.saveAndFlush(new SessionParticipantCursor(counted.getId(), firstNotify));
        appendNotify(counted.getId(), 2L);
        appendNotify(counted.getId(), 3L);
        appendNotify(withoutCursor.getId(), 4L);
        appendWake(counted.getId(), "deferred", 5L);
        appendRaw("not-a-uuid", "notify", 6L);
        SessionParticipantService.ListView view = service.list(ownerId, workspaceId, sessionId);
        Map<UUID, Integer> unread = new LinkedHashMap<>();
        view.participants().forEach(row -> unread.put(row.participantId(),
                row.readCursor() == null ? 0 : row.readCursor().mentionCount()));
        assertNotNull(unread.get(counted.getId()), "counted participant must be in the roster");
        assertEquals(2, unread.get(counted.getId()),
                "two notify rows sit past the pointer; deferred/non-uuid rows must not count");
        assertEquals(0, unread.get(withoutCursor.getId()),
                "a participant without a cursor row counts nothing (null threshold)");
    }
    private long appendNotify(UUID participantId, long sequenceHint) {
        return appendWake(participantId, "notify", sequenceHint);
    }
    private long appendWake(UUID participantId, String outcome, long sequenceHint) {
        return appendRaw(participantId.toString(), outcome, sequenceHint);
    }
    private long appendRaw(String participantId, String outcome, long sequenceHint) {
        ObjectNode payload = json.createObjectNode();
        payload.put("outcome", outcome);
        payload.put("participantId", participantId);
        payload.put("wakeRoundId", "wake:p670:" + sequenceHint);
        return events.append(sessionId, workspaceId, ownerId, "wake_dispatch", payload).getSequence();
    }
    private AuthResponse register(String label) {
        var response = restClient.postForEntity(url("/api/v1/auth/register"),
                new RegisterRequest(label.toLowerCase(java.util.Locale.ROOT).replaceAll("[^a-z0-9]", "")
                        + "-" + UUID.randomUUID() + "@test.com",
                        TestDataFactory.PASSWORD, label), AuthResponse.class);
        assertEquals(201, response.getStatusCode().value());
        assertNotNull(response.getBody());
        return response.getBody();
    }
}
