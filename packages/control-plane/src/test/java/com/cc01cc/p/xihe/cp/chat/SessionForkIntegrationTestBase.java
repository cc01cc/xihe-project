package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.support.TestAgentPrincipals;
import com.cc01cc.p.xihe.cp.integration.WorkspaceFixture;
import com.cc01cc.p.xihe.cp.AbstractIntegrationTest;
import com.cc01cc.p.xihe.cp.auth.AuthResponse;
import com.cc01cc.p.xihe.cp.auth.RegisterRequest;
import com.cc01cc.p.xihe.cp.context.service.EventStoreService;
import com.cc01cc.p.xihe.cp.principal.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.policy.entity.AuthorizationGrant;
import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
import com.cc01cc.p.xihe.cp.chat.entity.Message;
import com.cc01cc.p.xihe.cp.chat.entity.MessageRole;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceAgent;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceRole;
import com.cc01cc.p.xihe.cp.files.ChatAttachmentService;
import com.cc01cc.p.xihe.cp.files.ChatAttachmentTestData;
import com.cc01cc.p.xihe.cp.files.FileBindingService;
import com.cc01cc.p.xihe.cp.files.FileStorageService;
import com.cc01cc.p.xihe.cp.files.dto.AttachmentInfo;
import com.cc01cc.p.xihe.cp.policy.GrantPrincipalPathResolver;
import com.cc01cc.p.xihe.cp.principal.repository.AgentPrincipalRepository;
import com.cc01cc.p.xihe.cp.policy.repository.AuthorizationGrantRepository;
import com.cc01cc.p.xihe.cp.chat.repository.ChatRunRepository;
import com.cc01cc.p.xihe.cp.chat.repository.MessageRepository;
import com.cc01cc.p.xihe.cp.mcp.repository.McpInvocationRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionBranchRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionForkRequestRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionParticipantRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionRepository;
import com.cc01cc.p.xihe.cp.auth.repository.UserRepository;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceAgentRepository;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceRepository;
import com.cc01cc.p.xihe.cp.chat.service.BranchPathService;
import com.cc01cc.p.xihe.cp.chat.service.SessionService;
import tools.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.assertEquals;

abstract class SessionForkIntegrationTestBase extends AbstractIntegrationTest {
    static final Path BLOB_ROOT = Paths.get(
            System.getProperty("java.io.tmpdir"), "xihe-session-fork-it-" + UUID.randomUUID());

    @DynamicPropertySource
    static void registerAttachmentRoot(DynamicPropertyRegistry registry) {
        registry.add("XIHE_FILES_BASE_PATH", () -> BLOB_ROOT.toString());
    }

    @Autowired ObjectMapper objectMapper;

    @Autowired UserRepository userRepository;

    @Autowired WorkspaceRepository workspaceRepository;

    @Autowired WorkspaceFixture workspaceFixture;

    @Autowired AgentPrincipalRepository agentPrincipalRepository;

    @Autowired AuthorizationGrantRepository authorizationGrantRepository;

    @Autowired WorkspaceAgentRepository workspaceAgentRepository;

    @Autowired SessionRepository sessionRepository;

    @Autowired SessionParticipantRepository sessionParticipantRepository;

    @Autowired
    com.cc01cc.p.xihe.cp.provider.repository.ProviderConnectionRepository providerConnectionRepository;

    @Autowired SessionService sessionService;

    @Autowired ChatRunRepository chatRunRepository;

    @Autowired MessageRepository messageRepository;

    @Autowired McpInvocationRepository mcpInvocationRepository;

    @Autowired FileStorageService fileStorageService;

    @Autowired FileBindingService fileBindingService;

    @Autowired SessionForkRequestRepository forkRequestRepository;

    @Autowired SessionBranchRepository sessionBranchRepository;

    @Autowired JdbcTemplate jdbcTemplate;

    @Autowired SessionForkService sessionForkService;

    @Autowired BranchPathService branchPathService;

    @Autowired EventStoreService eventStoreService;

    @Autowired GrantPrincipalPathResolver principalPathResolver;

    @MockitoSpyBean ChatRunCancellationService cancellationSpy;

    @MockitoSpyBean
    ChatAttachmentService attachmentSpy;

    String userId;

    String workspaceId;

    String authToken;

    UUID principalId;

    @BeforeEach
    void registerUserAndWorkspace() throws Exception {
        String email = "session-fork-" + UUID.randomUUID().toString().substring(0, 8) + "@test.com";
        ResponseEntity<AuthResponse> registered = restClient.postForEntity(
                url("/api/v1/auth/register"),
                new RegisterRequest(email, com.cc01cc.p.xihe.cp.integration.TestDataFactory.PASSWORD,
                        "SessionForkTest"),
                AuthResponse.class);
        assertEquals(HttpStatus.CREATED, registered.getStatusCode());
        authToken = registered.getBody().getAccessToken();
        User user = userRepository.findByEmail(email).orElseThrow();
        userId = user.getId().toString();
        workspaceId = workspaceFixture.ensureOwnedWorkspace(user.getId()).getId().toString();
        if (!workspaceFixture.isMember(UUID.fromString(workspaceId), UUID.fromString(userId))) {
            workspaceFixture.bindWorkspaceRole(workspaceId, userId, WorkspaceRole.OWNER);
        }
        principalId = createBoundPrincipal();
    }

    @AfterAll
    static void cleanupTemporaryAttachmentRoot() throws IOException {
        if (!Files.exists(BLOB_ROOT)) {
            return;
        }
        Files.walkFileTree(BLOB_ROOT, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                Files.delete(file);
                return FileVisitResult.CONTINUE;
            }
            @Override
            public FileVisitResult postVisitDirectory(Path directory, IOException error) throws IOException {
                if (error != null) {
                    throw error;
                }
                Files.delete(directory);
                return FileVisitResult.CONTINUE;
            }
        });
    }

    String sourceToolCalls() {
        return """
                {"version":1,"truncated":false,"total":1,"calls":[
                  {"id":"call-fork-1","name":"read_file","arguments":"{}","status":"completed",
                   "startedAt":"2026-10-28T10:00:00Z","completedAt":"2026-10-28T10:00:01Z",
                   "result":"placeholder","truncated":false}]}
                """;
    }

    Source createSource(byte[] bytes, boolean corruptFileSize) throws Exception {
        com.cc01cc.p.xihe.cp.provider.entity.ProviderConnection chatConnection = ChatBindingTestSupport.ensureChatConnection(
                providerConnectionRepository, "USER", userId, "fork-" + UUID.randomUUID().toString().substring(0, 8), "openai");
        Session source = sessionService.createAgentSession(
                userId, workspaceId, "Fork source", "openai", "gpt-test", chatConnection.getId().toString(), principalId.toString());
        String branchId = branchPathService.ensureRootBranchId(source.getId().toString());
        String runId = UUID.randomUUID().toString();
        ChatRun run = new ChatRun(runId, source.getId().toString(), userId, workspaceId,
                "fork-source-" + runId, "a".repeat(64), "openai", "gpt-test", "none", "succeeded");
        run.setBranchId(branchId);
        run.setTerminalAt(Instant.now());
        run.setTerminalOutcome("success");
        run = chatRunRepository.saveAndFlush(run);
        Message userMessage = new Message(source.getId().toString(), MessageRole.USER, "parent prompt");
        userMessage.setRunId(runId);
        userMessage.setBranchId(branchId);
        userMessage = messageRepository.saveAndFlush(userMessage);
        Message assistantMessage = new Message(source.getId().toString(), MessageRole.ASSISTANT, "parent answer");
        assistantMessage.setRunId(runId);
        assistantMessage.setBranchId(branchId);
        assistantMessage.setToolCalls(sourceToolCalls());
        assistantMessage = messageRepository.saveAndFlush(assistantMessage);
        run.setUserMessageId(userMessage.getId().toString());
        run.setAssistantMessageId(assistantMessage.getId().toString());
        chatRunRepository.saveAndFlush(run);
        eventStoreService.append(source.getId().toString(), workspaceId, userId,
                "prompt.admitted", Map.of("message", Map.of("role", "human", "content", "parent prompt")),
                runId, branchId);
        eventStoreService.append(source.getId().toString(), workspaceId, userId,
                "assistant.responded", Map.of("message", Map.of("role", "ai", "content", "parent answer")),
                runId, branchId);
        FileStorageService.ChatAttachment sourceFile =
                createSourceFile(source, userMessage, bytes, corruptFileSize);
        return new Source(source, branchId, runId, assistantMessage.getId().toString(), sourceFile, bytes);
    }

    UUID createBoundPrincipal() throws Exception {
        AgentPrincipal principal = TestAgentPrincipals.newUserAgentPrincipal(UUID.fromString(userId));
        principal.setName("Session fork principal");
        principal.setCreatedByUserId(userId);
        var snapshot = objectMapper.createObjectNode();
        snapshot.set("permissions", objectMapper.createArrayNode());
        principal.setTemplateSnapshot(snapshot);
        principal = agentPrincipalRepository.saveAndFlush(principal);
        AuthorizationGrant grant = new AuthorizationGrant();
        grant.setGranterType("user");
        grant.setGranterId(UUID.fromString(userId));
        grant.setSubjectType("agent_principal");
        grant.setSubjectId(principal.getId());
        grant.setSource("template");
        grant.setReadState("read");
        grant.setPermissions(objectMapper.readTree(
                "[{\"actionClass\":\"action:read\"},{\"actionClass\":\"action:write\"}]"));
        authorizationGrantRepository.saveAndFlush(grant);
        var cap = objectMapper.readTree(
                "[{\"actionClass\":\"action:read\"},{\"actionClass\":\"action:write\"}]");
        workspaceAgentRepository.saveAndFlush(new WorkspaceAgent(principal.getId().toString(), workspaceId, cap));
        return principal.getId();
    }

    FileStorageService.ChatAttachment createSourceFile(
            Session session, Message message, byte[] bytes, boolean corruptSize)
            throws IOException {
        FileStorageService.ChatAttachment source = ChatAttachmentTestData.draft(
                fileStorageService, fileBindingService, UUID.fromString(userId),
                UUID.fromString(workspaceId), session.getId(), "source.txt",
                "text/plain", bytes);
        fileBindingService.deleteDraftBindings(List.of(source.fileId()));
        fileBindingService.bindMessage(message.getId(), source.fileId(), 0);
        source = fileBindingService.findChatAttachment(source.fileId()).orElseThrow();
        if (corruptSize) {
            jdbcTemplate.update(
                    "UPDATE blob_objects SET size_bytes = ? WHERE id = ?",
                    bytes.length + 1L, source.content().file().blobId());
        }
        message.setAttachments(objectMapper.writeValueAsString(List.of(new AttachmentInfo(
                source.fileId().toString(),
                source.content().file().filename(),
                source.content().mimeType(),
                source.content().sizeBytes(),
                "/api/v1/files/" + source.fileId()))));
        messageRepository.saveAndFlush(message);
        return source;
    }

    ResponseEntity<Map> postFork(Source source, String idempotencyKey, String anchorMessageId) {
        return postForkBody(source.session().getId().toString(), idempotencyKey,
                Map.of("sourceBranchId", source.branchId(), "anchorMessageId", anchorMessageId));
    }

    ResponseEntity<Map> postForkBody(String sessionId, String idempotencyKey, Object body) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(authToken);
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("Idempotency-Key", idempotencyKey);
        return restClient.exchange(url("/api/v1/sessions/" + sessionId + "/fork"),
                HttpMethod.POST, new HttpEntity<>(body, headers), Map.class);
    }

    ResponseEntity<Map> getBranches(String sessionId) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(authToken);
        return restClient.exchange(url("/api/v1/sessions/" + sessionId + "/branches"),
                HttpMethod.GET, new HttpEntity<>(headers), Map.class);
    }

    ResponseEntity<Map> postBranch(Source source, String key, String sourceBranchId,
                                           String anchorMessageId) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(authToken);
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("Idempotency-Key", key);
        Map<String, Object> body = Map.of(
                "sourceBranchId", sourceBranchId,
                "anchorMessageId", anchorMessageId);
        return restClient.exchange(url("/api/v1/sessions/" + source.session().getId() + "/branches"),
                HttpMethod.POST, new HttpEntity<>(body, headers), Map.class);
    }

    ResponseEntity<Map> postCompact(String sessionId, Map<String, Object> body) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(authToken);
        headers.setContentType(MediaType.APPLICATION_JSON);
        return restClient.exchange(url("/api/v1/sessions/" + sessionId + "/compact"),
                HttpMethod.POST, new HttpEntity<>(body, headers), Map.class);
    }

    ResponseEntity<List<Map<String, Object>>> getChildMessages(String childSessionId) {
        return getMessages(childSessionId, branchPathService.ensureRootBranchId(childSessionId));
    }

    ResponseEntity<List<Map<String, Object>>> getMessages(String sessionId, String branchId) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(authToken);
        return restClient.exchange(url("/api/v1/sessions/" + sessionId + "/messages?branchId=" + branchId),
                HttpMethod.GET, new HttpEntity<>(headers), new ParameterizedTypeReference<>() { });
    }

    ResponseEntity<Map> getMessagesWithoutBranch(String sessionId) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(authToken);
        return restClient.exchange(url("/api/v1/sessions/" + sessionId + "/messages"),
                HttpMethod.GET, new HttpEntity<>(headers), Map.class);
    }

    ResponseEntity<Map> deleteSession(String sessionId) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(authToken);
        return restClient.exchange(url("/api/v1/sessions/" + sessionId), HttpMethod.DELETE,
                new HttpEntity<>(headers), Map.class);
    }

    ResponseEntity<Map> deleteAttachment(Source source) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(authToken);
        return restClient.exchange(url("/api/v1/sessions/" + source.session().getId()
                        + "/attachments/" + source.file().fileId()),
                HttpMethod.DELETE, new HttpEntity<>(headers), Map.class);
    }

    int countRows(String sql, Object sessionId) {
        return jdbcTemplate.queryForObject(sql, Integer.class, sessionId);
    }

    List<Map<String, Object>> rootPathSnapshot(String sessionId, String branchId) {
        return jdbcTemplate.queryForList(
                "select id, content, created_at, run_id, role, branch_id from messages "
                        + "where session_id = ? and branch_id = ? order by created_at, id",
                UUID.fromString(sessionId), UUID.fromString(branchId));
    }

    void reduceWorkspaceCapToReadOnly() throws Exception {
        var readOnly = objectMapper.readTree("[{\"actionClass\":\"action:read\"}]");
        workspaceAgentRepository.saveAndFlush(new WorkspaceAgent(principalId.toString(), workspaceId, readOnly));
    }

    static List<UUID> sessionIds(GrantPrincipalPathResolver.AgentPath path) {
        return path.sessionPath().stream()
                .map(com.cc01cc.p.xihe.cp.chat.service.SessionReadService.SessionPathView::id)
                .toList();
    }

    record Source(Session session, String branchId, String runId, String anchorMessageId,
                         FileStorageService.ChatAttachment file, byte[] bytes) { }
}
