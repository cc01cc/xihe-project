package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.integration.WorkspaceFixture;
import com.cc01cc.p.xihe.cp.AbstractIntegrationTest;
import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.auth.AuthResponse;
import com.cc01cc.p.xihe.cp.auth.RegisterRequest;
import com.cc01cc.p.xihe.cp.config.JwtTokenProvider;
import com.cc01cc.p.xihe.cp.chat.entity.ChatApproval;
import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.workspace.entity.Workspace;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceRole;
import com.cc01cc.p.xihe.cp.integration.TestDataFactory;
import com.cc01cc.p.xihe.cp.policy.SessionPolicyState;
import com.cc01cc.p.xihe.cp.chat.repository.ChatApprovalRepository;
import com.cc01cc.p.xihe.cp.chat.repository.ChatRunRepository;
import com.cc01cc.p.xihe.cp.policy.repository.PolicyRuleRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionRepository;
import com.cc01cc.p.xihe.cp.auth.repository.UserRepository;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceRepository;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.client.DefaultResponseErrorHandler;
import com.cc01cc.p.xihe.cp.support.TestRestClient;
import tools.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

abstract class ApprovalIntegrationTestBase extends AbstractIntegrationTest {
    static HttpServer agentServer;

    static final AtomicReference<Integer> AGENT_DECISION_STATUS = new AtomicReference<>(200);

    static final AtomicReference<String> AGENT_DECISION_AUTH = new AtomicReference<>("");

    static final AtomicReference<String> AGENT_DECISION_BODY = new AtomicReference<>("");

    @Autowired
    UserRepository userRepository;

    @Autowired
    WorkspaceRepository workspaceRepository;

    @Autowired
    WorkspaceFixture workspaceFixture;

    @Autowired
    SessionRepository sessionRepository;

    @Autowired
    ChatRunRepository chatRunRepository;

    @Autowired
    ChatApprovalRepository approvalRepository;

    @Autowired
    JwtTokenProvider jwtTokenProvider;

    @Autowired
    ApprovalService approvalService;

    @Autowired
    AuditLogger auditLogger;

    @Autowired
    ObjectMapper objectMapper;

    @Autowired
    SessionPolicyState sessionPolicyState;

    @Autowired
    com.cc01cc.p.xihe.cp.policy.SessionApprovalMode sessionApprovalMode;

    @Autowired
    PolicyRuleRepository policyRuleRepository;

    @Autowired
    com.cc01cc.p.xihe.cp.policy.PolicyRevision policyRevision;

    String authToken;

    String userId;

    String workspaceId;

    String sessionId;

    String runId;

    String requestId;

    @DynamicPropertySource
    static void configureAgent(DynamicPropertyRegistry registry) {
        try {
            agentServer = HttpServer.create(new InetSocketAddress(0), 0);
            agentServer.createContext("/internal/v1/agent/approval/respond", exchange -> {
                String auth = exchange.getRequestHeaders().getFirst("Authorization");
                AGENT_DECISION_AUTH.set(auth == null ? "" : auth);
                AGENT_DECISION_BODY.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                byte[] body = "{\"status\":\"accepted\"}".getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", MediaType.APPLICATION_JSON_VALUE);
                exchange.sendResponseHeaders(AGENT_DECISION_STATUS.get(), body.length);
                try (OutputStream output = exchange.getResponseBody()) {
                    output.write(body);
                }
            });
            agentServer.createContext("/internal/v1/agent/health", exchange -> {
                byte[] body = "{\"status\":\"ok\",\"liveness\":\"up\",\"llmReady\":\"ready\",\"configRevision\":\"test-revision\"}"
                        .getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", MediaType.APPLICATION_JSON_VALUE);
                exchange.sendResponseHeaders(200, body.length);
                try (OutputStream output = exchange.getResponseBody()) {
                    output.write(body);
                }
            });
            agentServer.start();
        } catch (IOException e) {
            throw new ExceptionInInitializerError(e);
        }
        registry.add("cp.agent-base-url", () -> "http://localhost:" + agentServer.getAddress().getPort());
    }

    @AfterAll
    static void stopAgentServer() {
        if (agentServer != null) {
            agentServer.stop(0);
        }
    }

    @BeforeEach
    void setUp() {
        AGENT_DECISION_STATUS.set(200);
        AGENT_DECISION_BODY.set("");
        String email = "approval-int-" + UUID.randomUUID().toString().substring(0, 8) + "@test.com";
        RegisterRequest register = new RegisterRequest(email, TestDataFactory.PASSWORD, "ApprovalIntTest");
        ResponseEntity<AuthResponse> regResponse = restClient.postForEntity(
                baseUrl + "/api/v1/auth/register", register, AuthResponse.class);
        authToken = regResponse.getBody().getAccessToken();
        User user = userRepository.findByEmail(email).orElseThrow();
        userId = user.getId().toString();
        Workspace ws = workspaceFixture.ensureOwnedWorkspace(UUID.fromString(userId));
        workspaceId = ws.getId().toString();
        workspaceFixture.bindWorkspaceRole(workspaceId, userId, WorkspaceRole.OWNER);
        authToken = jwtTokenProvider.createAccessToken(userId, email, "USER", workspaceId, 0);
        sessionId = UUID.randomUUID().toString();
        Session session = new Session(workspaceId, userId, "Approval Integration");
        session.setId(UUID.fromString(sessionId));
        sessionRepository.save(session);
        runId = UUID.randomUUID().toString();
        requestId = UUID.randomUUID().toString();
    }

    ChatRun activeRun(String status) {
        ChatRun run = new ChatRun(runId, sessionId, userId, workspaceId,
                "idem-" + UUID.randomUUID(), "hash", "openai", "gpt-test", "workspace", status);
        return chatRunRepository.save(run);
    }

    ChatApproval pendingApproval(String reqId, Instant expiresAt) {
        ChatApproval approval = new ChatApproval(
                reqId,
                runId,
                sessionId,
                userId,
                workspaceId,
                "request_approval",
                "delete file",
                "README.md",
                "pending",
                expiresAt);
        return approvalRepository.save(approval);
    }

    ResponseEntity<Map> decide(String reqId, boolean approved) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(authToken);
        headers.setContentType(MediaType.APPLICATION_JSON);
        return restClient.exchange(
                baseUrl + "/api/v1/chat/approvals/" + reqId + "/decision",
                HttpMethod.POST, new HttpEntity<>(Map.of("decision", approved ? "once" : "reject"), headers), Map.class);
    }

    TestRestClient noErrorClient() {
        TestRestClient client = new TestRestClient();
        client.setErrorHandler(new DefaultResponseErrorHandler() {
            @Override
            public boolean hasError(HttpStatusCode statusCode) {
                return false;
            }
        });
        return client;
    }

    HttpEntity<Map<String, Object>> authorizedBody(boolean approved) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(authToken);
        headers.setContentType(MediaType.APPLICATION_JSON);
        return new HttpEntity<>(Map.of("decision", approved ? "once" : "reject"), headers);
    }

    ResponseEntity<Map> decideWithoutErrorHandling(String reqId, Map<String, Object> body) {
        return noErrorClient().exchange(
                baseUrl + "/api/v1/chat/approvals/" + reqId + "/decision",
                HttpMethod.POST, new HttpEntity<>(body, authorizedHeaders()), Map.class);
    }

    ChatApproval pendingToolApproval(String reqId, String tool, String run, String session,
                                             String user, String workspace, Instant expiresAt) {
        ChatApproval approval = new ChatApproval(
                reqId,
                run,
                session,
                user,
                workspace,
                tool,
                "Execute " + tool,
                "preview",
                "pending",
                expiresAt);
        return approvalRepository.save(approval);
    }

    ResponseEntity<Map> decideWithBody(String reqId, Map<String, Object> body) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(authToken);
        headers.setContentType(MediaType.APPLICATION_JSON);
        return restClient.exchange(
                baseUrl + "/api/v1/chat/approvals/" + reqId + "/decision",
                HttpMethod.POST, new HttpEntity<>(body, headers), Map.class);
    }

    HttpHeaders authorizedHeaders() {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(authToken);
        headers.setContentType(MediaType.APPLICATION_JSON);
        return headers;
    }
}
