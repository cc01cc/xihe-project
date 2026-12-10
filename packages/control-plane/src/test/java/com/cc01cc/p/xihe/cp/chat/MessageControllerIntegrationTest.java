package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.integration.WorkspaceFixture;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import com.cc01cc.p.xihe.cp.AbstractReusableIntegrationTest;
import com.cc01cc.p.xihe.cp.auth.AuthResponse;
import com.cc01cc.p.xihe.cp.auth.RegisterRequest;
import com.cc01cc.p.xihe.cp.config.JwtTokenProvider;
import com.cc01cc.p.xihe.cp.chat.entity.Message;
import com.cc01cc.p.xihe.cp.chat.entity.MessageRole;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.workspace.entity.Workspace;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceRole;
import com.cc01cc.p.xihe.cp.files.ChatAttachmentTestData;
import com.cc01cc.p.xihe.cp.files.FileBindingService;
import com.cc01cc.p.xihe.cp.files.FileStorageService;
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
import static org.junit.jupiter.api.Assertions.assertTrue;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class MessageControllerIntegrationTest extends AbstractReusableIntegrationTest {

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private WorkspaceRepository workspaceRepository;

    @Autowired
    private SessionRepository sessionRepository;

    @Autowired
    private MessageRepository messageRepository;

    @Autowired
    private FileStorageService fileStorageService;

    @Autowired
    private FileBindingService fileBindingService;

    @Autowired
    private WorkspaceFixture workspaceFixture;

    @Autowired
    private JwtTokenProvider jwtTokenProvider;

    @Autowired
    private BranchPathService branchPathService;

    private String authToken;
    private String userId;
    private String workspaceId;
    private String sessionId;
    private String branchId;
    private Message message;

    @BeforeEach
    void setUp() {
        String email = "msg-int-" + UUID.randomUUID().toString().substring(0, 8) + "@test.com";
        ResponseEntity<AuthResponse> reg = restClient.postForEntity(
                baseUrl + "/api/v1/auth/register", new RegisterRequest(email, TestDataFactory.PASSWORD, "MsgInt"), AuthResponse.class);
        String baseToken = reg.getBody().getAccessToken();

        User user = userRepository.findByEmail(email).orElseThrow();
        userId = user.getId().toString();
        Workspace ws = workspaceFixture.ensureOwnedWorkspace(UUID.fromString(userId));
        workspaceId = ws.getId().toString();
        workspaceFixture.bindWorkspaceRole(workspaceId, userId, WorkspaceRole.OWNER);
        authToken = jwtTokenProvider.createAccessToken(userId, email, "USER", workspaceId, 0);

        sessionId = UUID.randomUUID().toString();
        Session session = new Session(workspaceId, userId, "Message Int Test");
        session.setId(UUID.fromString(sessionId));
        sessionRepository.save(session);
        branchId = branchPathService.ensureRootBranchId(sessionId);

        message = new Message(sessionId, MessageRole.USER, "Integration message");
        message.setBranchId(branchId);
        messageRepository.save(message);
    }

    @Test
    void listMessages_returnsHistory() {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(authToken);
        ResponseEntity<List> response = restClient.exchange(
                baseUrl + "/api/v1/sessions/" + sessionId + "/messages?branchId=" + branchId,
                HttpMethod.GET, new HttpEntity<>(headers), List.class);

        assertEquals(HttpStatus.OK, response.getStatusCode());
        List<Map<String, Object>> body = response.getBody();
        assertNotNull(body);
        assertEquals(1, body.size());
        assertEquals("Integration message", body.get(0).get("content"));
    }

    @Test
    void deleteMessage_hardDeletesAndLeavesOrphanAttachment() {
        FileStorageService.ChatAttachment file = ChatAttachmentTestData.textDraft(
                fileStorageService, fileBindingService,
                UUID.fromString(userId), UUID.fromString(workspaceId),
                UUID.fromString(sessionId), "msg.txt");
        fileBindingService.clearMessageBindings(message.getId());
        fileBindingService.deleteDraftBindings(List.of(file.fileId()));
        fileBindingService.bindMessage(message.getId(), file.fileId(), 0);

        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(authToken);
        ResponseEntity<Map> response = restClient.exchange(
                baseUrl + "/api/v1/sessions/" + sessionId + "/messages/" + message.getId(),
                HttpMethod.DELETE, new HttpEntity<>(headers), Map.class);

        assertEquals(HttpStatus.OK, response.getStatusCode());
        assertEquals(message.getId().toString(), response.getBody().get("deleted"));
        assertFalse(messageRepository.findById(message.getId()).isPresent());
        assertTrue(fileBindingService.findChatAttachment(file.fileId()).isEmpty());
        assertEquals("deleted", fileStorageService.find(file.fileId()).orElseThrow().status());
    }
}
