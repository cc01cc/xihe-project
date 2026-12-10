package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.AbstractH2Test;
import com.cc01cc.p.xihe.cp.auth.AuthResponse;
import com.cc01cc.p.xihe.cp.config.JwtTokenProvider;
import com.cc01cc.p.xihe.cp.auth.RegisterRequest;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.chat.entity.SessionParticipant;
import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.integration.TestDataFactory;
import com.cc01cc.p.xihe.cp.chat.repository.ChatRunRepository;
import com.cc01cc.p.xihe.cp.chat.repository.MessageRepository;
import com.cc01cc.p.xihe.cp.provider.repository.ProviderConnectionRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionRepository;
import com.cc01cc.p.xihe.cp.auth.repository.UserRepository;
import com.cc01cc.p.xihe.cp.provider.service.ApiRequestTemplateService;
import com.cc01cc.p.xihe.cp.chat.service.BranchPathService;
import com.cc01cc.p.xihe.cp.chat.service.SessionParticipantService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * task-1365 反证（真 DB）：没有 TO 的会话发消息只落消息、不建 run；后加入的代理从游标 0 读到全部历史。
 */
class SessionNoAgentSendIntegrationTest extends AbstractH2Test {

    @Autowired private UserRepository userRepository;
    @Autowired private SessionRepository sessionRepository;
    @Autowired private ChatRunRepository chatRunRepository;
    @Autowired private MessageRepository messageRepository;
    @Autowired private ProviderConnectionRepository providerConnectionRepository;
    @Autowired private ApiRequestTemplateService apiRequestTemplates;
    @Autowired private BranchPathService branchPathService;
    @Autowired private JwtTokenProvider jwtTokenProvider;
    @Autowired private SessionParticipantService sessionParticipantService;

    private String token;
    private String userId;
    private String sessionId;
    private String branchId;

    @BeforeEach
    void fixture() {
        String email = "no-agent-" + UUID.randomUUID().toString().substring(0, 8) + "@test.com";
        restClient.postForEntity(url("/api/v1/auth/register"),
                new RegisterRequest(email, TestDataFactory.PASSWORD, "NoAgent"), AuthResponse.class);
        User user = userRepository.findByEmail(email).orElseThrow();
        userId = user.getId().toString();
        token = jwtTokenProvider.createAccessToken(userId, email, "USER", null, 0);

        Session session = new Session(null, userId, "No Agent Session");
        sessionId = UUID.randomUUID().toString();
        session.setId(UUID.fromString(sessionId));
        ChatBindingTestSupport.bindNewChatConnection(
                session, providerConnectionRepository, apiRequestTemplates, userId);
        sessionRepository.save(session);
        branchId = branchPathService.ensureRootBranchId(sessionId);
    }

    @Test
    void messageWithoutAnyAgentPersistsMessageAndCreatesNoRun() {
        ResponseEntity<Map> response = send("hello without an agent");

        assertEquals(202, response.getStatusCode().value(), String.valueOf(response.getBody()));
        assertNotNull(response.getBody());
        assertEquals("message_only", response.getBody().get("status"));
        assertNull(response.getBody().get("runId"));
        assertEquals(1, messageRepository.countBySessionId(sessionId));
        List<?> runs = chatRunRepository.findBySessionIdOrderByCreatedAtDescIdDesc(
                sessionId, PageRequest.of(0, 10));
        assertTrue(runs.isEmpty(), "no TO must leave chat_runs at 0 rows, found " + runs.size());
    }

    @Test
    void lateJoiningAgentReadsAllHistoryFromCursorZero() {
        assertEquals(202, send("one").getStatusCode().value());
        assertEquals(202, send("two").getStatusCode().value());
        assertEquals(202, send("three").getStatusCode().value());
        assertEquals(3, messageRepository.countBySessionId(sessionId));
        assertTrue(chatRunRepository.findBySessionIdOrderByCreatedAtDescIdDesc(
                sessionId, PageRequest.of(0, 10)).isEmpty());

        sessionParticipantService.ensureDefaultToParticipant(
                UUID.fromString(sessionId), UUID.randomUUID().toString());

        List<SessionParticipantService.ParticipantView> participants =
                sessionParticipantService.list(userId, null, sessionId).participants();
        assertEquals(1, participants.size());
        SessionParticipantService.ParticipantView agent = participants.get(0);
        assertEquals(SessionParticipant.KIND_AGENT, agent.principalKind());
        assertEquals(SessionParticipant.WAKE_ALL_MESSAGES, agent.wakePolicy());
        assertNotNull(agent.readCursor());
        assertEquals(0L, agent.readCursor().lastReadEventSeq());
        assertEquals(3, messageRepository.countBySessionId(sessionId),
                "the late-joining agent's window starts at cursor 0, so all 3 messages remain readable");
    }

    private ResponseEntity<Map> send(String content) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(token);
        headers.setContentType(MediaType.APPLICATION_JSON);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("sessionId", sessionId);
        body.put("branchId", branchId);
        body.put("content", content);
        body.put("toolMode", "none");
        return restClient.exchange(url("/api/v1/chat"), HttpMethod.POST,
                new HttpEntity<>(body, headers), Map.class);
    }
}
