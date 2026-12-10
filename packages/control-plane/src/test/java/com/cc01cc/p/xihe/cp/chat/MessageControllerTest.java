package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.integration.WorkspaceFixture;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.ActiveProfiles;
import com.cc01cc.p.xihe.cp.support.TestRestClient;
import com.cc01cc.p.xihe.cp.AbstractH2Test;
import com.cc01cc.p.xihe.cp.config.JwtTokenProvider;
import com.cc01cc.p.xihe.cp.auth.AuthResponse;
import com.cc01cc.p.xihe.cp.auth.RegisterRequest;
import com.cc01cc.p.xihe.cp.chat.entity.Message;
import com.cc01cc.p.xihe.cp.chat.entity.MessageRole;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.workspace.entity.Workspace;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceRole;
import com.cc01cc.p.xihe.cp.integration.TestDataFactory;
import com.cc01cc.p.xihe.cp.chat.repository.MessageRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionRepository;
import com.cc01cc.p.xihe.cp.auth.repository.UserRepository;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceRepository;
import com.cc01cc.p.xihe.cp.chat.service.BranchPathService;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("h2")
class MessageControllerTest extends AbstractH2Test {

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private WorkspaceRepository workspaceRepository;

    @Autowired
    private SessionRepository sessionRepository;

    @Autowired
    private MessageRepository messageRepository;

    @Autowired
    private WorkspaceFixture workspaceFixture;

    @Autowired
    private JwtTokenProvider jwtTokenProvider;

    @Autowired
    private BranchPathService branchPathService;

    @LocalServerPort
    private int serverPort;

    private String authToken;
    private String userId;
    private String workspaceId;
    private String sessionId;
    private String branchId;
    private Message message;

    @BeforeEach
    void setUp() {
        this.baseUrl = "http://localhost:" + serverPort;
        this.restClient = new TestRestClient();
        restClient.setErrorHandler(new org.springframework.web.client.DefaultResponseErrorHandler() {
            @Override
            public boolean hasError(org.springframework.http.client.ClientHttpResponse response) throws java.io.IOException {
                HttpStatus status = HttpStatus.resolve(response.getStatusCode().value());
                return status != null && status.is5xxServerError();
            }
        });

        String email = "msg-ctrl-" + UUID.randomUUID().toString().substring(0, 8) + "@test.com";
        ResponseEntity<AuthResponse> reg = restClient.postForEntity(
                baseUrl + "/api/v1/auth/register", new RegisterRequest(email, TestDataFactory.PASSWORD, "MsgCtrl"), AuthResponse.class);
        String baseToken = reg.getBody().getAccessToken();

        User user = userRepository.findByEmail(email).orElseThrow();
        userId = user.getId().toString();
        Workspace ws = workspaceFixture.createOwnedWorkspace("msg-test-workspace", userId);
        workspaceId = ws.getId().toString();
        workspaceFixture.bindWorkspaceRole(workspaceId, userId, WorkspaceRole.OWNER);

        authToken = jwtTokenProvider.createAccessToken(userId, email, "USER", workspaceId, 0);

        sessionId = UUID.randomUUID().toString();
        Session session = new Session(workspaceId, userId, "Message Test");
        session.setId(UUID.fromString(sessionId));
        sessionRepository.save(session);
        branchId = branchPathService.ensureRootBranchId(sessionId);

        message = new Message(sessionId, MessageRole.USER, "Hello");
        message.setBranchId(branchId);
        messageRepository.save(message);
    }

    @Test
    void listMessages_returnsMessagesForSession() {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(authToken);
        HttpEntity<Void> request = new HttpEntity<>(headers);

        ResponseEntity<List> response = restClient.exchange(
                baseUrl + "/api/v1/sessions/" + sessionId + "/messages?branchId=" + branchId,
                HttpMethod.GET, request, List.class);

        assertEquals(HttpStatus.OK, response.getStatusCode());
        List<Map<String, Object>> body = response.getBody();
        assertNotNull(body);
        assertEquals(1, body.size());
        assertEquals("Hello", body.get(0).get("content"));
        assertEquals("USER", body.get(0).get("role"));
        assertNotNull(body.get(0).get("attachments"));
    }

    @Test
    void deleteMessage_removesMessage() {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(authToken);
        HttpEntity<Void> request = new HttpEntity<>(headers);

        ResponseEntity<Map> response = restClient.exchange(
                baseUrl + "/api/v1/sessions/" + sessionId + "/messages/" + message.getId(),
                HttpMethod.DELETE, request, Map.class);

        assertEquals(HttpStatus.OK, response.getStatusCode());
        assertEquals(message.getId().toString(), response.getBody().get("deleted"));
        assertFalse(messageRepository.findById(message.getId()).isPresent());
    }

    @Test
    void listMessages_withoutAuth_returns401() {
        ResponseEntity<Map> response = restClient.getForEntity(
                baseUrl + "/api/v1/sessions/" + sessionId + "/messages?branchId=" + branchId, Map.class);
        assertEquals(HttpStatus.UNAUTHORIZED, response.getStatusCode());
    }
}
