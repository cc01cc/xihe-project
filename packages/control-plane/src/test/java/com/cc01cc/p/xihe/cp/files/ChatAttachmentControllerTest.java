package com.cc01cc.p.xihe.cp.files;

import com.cc01cc.p.xihe.cp.integration.WorkspaceFixture;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.core.io.FileSystemResource;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import com.cc01cc.p.xihe.cp.support.TestRestClient;
import com.cc01cc.p.xihe.cp.AbstractH2Test;
import com.cc01cc.p.xihe.cp.auth.AuthResponse;
import com.cc01cc.p.xihe.cp.auth.RegisterRequest;
import com.cc01cc.p.xihe.cp.config.JwtTokenProvider;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.files.dto.AttachmentInfo;
import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.workspace.entity.Workspace;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceRole;
import com.cc01cc.p.xihe.cp.integration.TestDataFactory;
import com.cc01cc.p.xihe.cp.chat.repository.SessionRepository;
import com.cc01cc.p.xihe.cp.auth.repository.UserRepository;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceRepository;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertThrows;

// XIHE_INSTANCE_ID is launcher-owned (InstanceIdentityInitializer fails fast without it); the H2
// lane supplies one fixed value until the instance-identity lane sets it for every test context.
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "XIHE_INSTANCE_ID=11111111-1111-4111-8111-111111111111")
@ActiveProfiles("h2")
class ChatAttachmentControllerTest extends AbstractH2Test {

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private WorkspaceRepository workspaceRepository;

    @Autowired
    private WorkspaceFixture workspaceFixture;

    @Autowired
    private SessionRepository sessionRepository;

    @Autowired
    private FileStorageService fileStorageService;

    @Autowired
    private FileBindingService fileBindingService;

    @Autowired
    private ChatAttachmentService chatAttachmentService;

    @Autowired
    private JwtTokenProvider jwtTokenProvider;

    @Autowired
    private org.springframework.jdbc.core.JdbcTemplate jdbc;

    @LocalServerPort
    private int serverPort;

    private String authToken;
    private String userId;
    private String workspaceId;
    private String sessionId;

    @BeforeEach
    void setUp() {
        String basePath = System.getProperty("java.io.tmpdir") + "/xihe-test/blobs-"
                + System.getProperty("surefire.forkNumber", "0");
        ChatAttachmentTestData.ensureBlobRoot(Path.of(basePath));

        this.baseUrl = "http://localhost:" + serverPort;
        this.restClient = new TestRestClient();
        restClient.setFailOnServerErrorsOnly();

        String email = "attach-ctrl-" + UUID.randomUUID().toString().substring(0, 8) + "@test.com";
        ResponseEntity<AuthResponse> reg = restClient.postForEntity(
                baseUrl + "/api/v1/auth/register", new RegisterRequest(email, TestDataFactory.PASSWORD, "AttachCtrl"), AuthResponse.class);
        reg.getBody().getAccessToken();

        User user = userRepository.findByEmail(email).orElseThrow();
        userId = user.getId().toString();
        Workspace ws = workspaceFixture.createOwnedWorkspace("attach-test-workspace", userId);
        workspaceId = ws.getId().toString();
        workspaceFixture.bindWorkspaceRole(workspaceId, userId, WorkspaceRole.OWNER);

        authToken = jwtTokenProvider.createAccessToken(userId, email, "USER", workspaceId, 0);

        sessionId = UUID.randomUUID().toString();
        Session session = ChatAttachmentTestData.sessionWithConfigSnapshot(
                workspaceId, userId, UUID.fromString(sessionId), "Attachment Test");
        sessionRepository.save(session);
    }

    @AfterEach
    void tearDown() throws IOException {
        String basePath = System.getProperty("java.io.tmpdir") + "/xihe-test/blobs-"
                + System.getProperty("surefire.forkNumber", "0");
        Path root = Path.of(basePath);
        if (Files.exists(root)) {
            Files.walk(root).sorted((a, b) -> -a.compareTo(b)).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException e) {
                    // ignore cleanup errors
                }
            });
        }
    }

    @Test
    void uploadAttachments_withValidFiles_returnsSuccess() throws IOException {
        Path tempDir = Files.createTempDirectory("attach");
        Path tempFile = tempDir.resolve("test.png");
        Files.write(tempFile, "image-data".getBytes());

        MultiValueMap<String, Object> body = new LinkedMultiValueMap<>();
        body.add("files", new FileSystemResource(tempFile));

        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(authToken);
        headers.setContentType(MediaType.MULTIPART_FORM_DATA);
        HttpEntity<MultiValueMap<String, Object>> request = new HttpEntity<>(body, headers);

        ResponseEntity<Map> response = restClient.exchange(
                baseUrl + "/api/v1/sessions/" + sessionId + "/attachments",
                HttpMethod.POST, request, Map.class);

        assertEquals(HttpStatus.OK, response.getStatusCode());
        Map<String, Object> result = response.getBody();
        assertNotNull(result);
        List<?> success = (List<?>) result.get("success");
        assertEquals(1, success.size());
        Map<String, Object> file = (Map<String, Object>) success.get(0);
        assertNotNull(file.get("id"));
        assertEquals("test.png", file.get("name"));
        assertEquals("/api/v1/files/" + file.get("id"), file.get("url"));
        assertEquals(0, ((List<?>) result.get("failed")).size());

        assertTrue(fileStorageService.find(UUID.fromString(String.valueOf(file.get("id"))))
                .isPresent());
    }

    @Test
    void uploadAttachments_overBlobQuota_returnsPartialFailureAndPersistsNothing()
            throws IOException {
        jdbc.update("INSERT INTO config (id, layer, domain, config_key, config_value,"
                        + " updated_by, updated_at, created_at)"
                        + " VALUES (?, 'instance', 'multiuser-policy', 'maxBlobBytesPerUser',"
                        + " '4', 'test', now(), now())",
                UUID.randomUUID());
        try {
            Path tempDir = Files.createTempDirectory("attach-quota");
            Path tempFile = tempDir.resolve("too-big.txt");
            Files.write(tempFile, "eight...".getBytes());
            int blobsBefore = jdbc.queryForObject(
                    "SELECT count(*) FROM blob_objects", Integer.class);

            MultiValueMap<String, Object> body = new LinkedMultiValueMap<>();
            body.add("files", new FileSystemResource(tempFile));
            HttpHeaders headers = new HttpHeaders();
            headers.setBearerAuth(authToken);
            headers.setContentType(MediaType.MULTIPART_FORM_DATA);

            ResponseEntity<Map> response = restClient.exchange(
                    baseUrl + "/api/v1/sessions/" + sessionId + "/attachments",
                    HttpMethod.POST, new HttpEntity<>(body, headers), Map.class);

            assertEquals(HttpStatus.OK, response.getStatusCode());
            Map<String, Object> result = response.getBody();
            assertNotNull(result);
            assertEquals(0, ((List<?>) result.get("success")).size());
            List<?> failed = (List<?>) result.get("failed");
            assertEquals(1, failed.size());
            String reason = String.valueOf(((Map<?, ?>) failed.get(0)).get("reason"));
            assertTrue(reason.contains("PRINCIPAL_QUOTA_EXCEEDED"), reason);
            assertTrue(reason.contains("Principal quota exceeded"), reason);
            assertEquals(0, jdbc.queryForObject(
                    "SELECT count(*) FROM files WHERE owner_user_id = ?",
                    Integer.class, UUID.fromString(userId)));
            assertEquals(blobsBefore, jdbc.queryForObject(
                    "SELECT count(*) FROM blob_objects", Integer.class));
            assertEquals(0, jdbc.queryForObject(
                    "SELECT count(*) FROM session_draft_files WHERE session_id = ?",
                    Integer.class, UUID.fromString(sessionId)));
        } finally {
            jdbc.update("DELETE FROM config WHERE layer = 'instance'"
                    + " AND domain = 'multiuser-policy' AND config_key = 'maxBlobBytesPerUser'");
        }
    }

    @Test
    void admittedMessageAttachmentReferencesResolveToMetadataOnly() throws IOException {
        FileStorageService.ChatAttachment file = ChatAttachmentTestData.textDraft(
                fileStorageService, fileBindingService,
                UUID.fromString(userId), UUID.fromString(workspaceId),
                UUID.fromString(sessionId), "admitted.txt");

        List<AttachmentInfo> resolved = chatAttachmentService.resolveAdmittedMessageAttachments(
                "[{\"fileId\":\"" + file.fileId() + "\",\"name\":\"admitted.txt\"}]");

        assertEquals(1, resolved.size());
        assertEquals(file.fileId().toString(), resolved.get(0).getId());
        assertEquals("admitted.txt", resolved.get(0).getName());
        assertEquals("text/plain", resolved.get(0).getType());
        assertEquals("admitted.txt".length(), resolved.get(0).getSize());
        assertEquals("/api/v1/files/" + file.fileId(), resolved.get(0).getUrl());
        assertThrows(IllegalStateException.class, () -> chatAttachmentService.resolveAdmittedMessageAttachments("{}"));
        assertThrows(IllegalStateException.class,
                () -> chatAttachmentService.resolveAdmittedMessageAttachments(
                        "[{\"fileId\":\"" + UUID.randomUUID() + "\"}]"));
    }

    @Test
    void uploadAttachments_withDisallowedExtension_returnsPartialFailure() throws IOException {
        Path tempDir = Files.createTempDirectory("attach");
        Path goodFile = tempDir.resolve("good.txt");
        Files.write(goodFile, "text".getBytes());
        Path badFile = tempDir.resolve("bad.exe");
        Files.write(badFile, "binary".getBytes());

        MultiValueMap<String, Object> body = new LinkedMultiValueMap<>();
        body.add("files", new FileSystemResource(goodFile));
        body.add("files", new FileSystemResource(badFile));

        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(authToken);
        headers.setContentType(MediaType.MULTIPART_FORM_DATA);
        HttpEntity<MultiValueMap<String, Object>> request = new HttpEntity<>(body, headers);

        ResponseEntity<Map> response = restClient.exchange(
                baseUrl + "/api/v1/sessions/" + sessionId + "/attachments",
                HttpMethod.POST, request, Map.class);

        assertEquals(HttpStatus.OK, response.getStatusCode());
        Map<String, Object> result = response.getBody();
        assertNotNull(result);
        assertEquals(1, ((List<?>) result.get("success")).size());
        assertEquals(1, ((List<?>) result.get("failed")).size());
        Map<String, Object> failed = (Map<String, Object>) ((List<?>) result.get("failed")).get(0);
        assertEquals("bad.exe", failed.get("fileName"));
    }

    @Test
    void getAttachmentMetadata_returnsFileInfo() throws IOException {
        Path tempDir = Files.createTempDirectory("attach");
        Path tempFile = tempDir.resolve("meta.pdf");
        Files.write(tempFile, "pdf-data".getBytes());

        MultiValueMap<String, Object> body = new LinkedMultiValueMap<>();
        body.add("files", new FileSystemResource(tempFile));

        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(authToken);
        headers.setContentType(MediaType.MULTIPART_FORM_DATA);
        HttpEntity<MultiValueMap<String, Object>> uploadRequest = new HttpEntity<>(body, headers);

        ResponseEntity<Map> uploadResponse = restClient.exchange(
                baseUrl + "/api/v1/sessions/" + sessionId + "/attachments",
                HttpMethod.POST, uploadRequest, Map.class);
        Map<String, Object> file = (Map<String, Object>) ((List<?>) uploadResponse.getBody().get("success")).get(0);
        String fileId = (String) file.get("id");

        ResponseEntity<Map> response = restClient.exchange(
                baseUrl + "/api/v1/sessions/" + sessionId + "/attachments/" + fileId,
                HttpMethod.GET, new HttpEntity<>(authHeaders()), Map.class);

        assertEquals(HttpStatus.OK, response.getStatusCode());
        Map<String, Object> meta = response.getBody();
        assertNotNull(meta);
        assertEquals(fileId, meta.get("id"));
        assertEquals("meta.pdf", meta.get("name"));
    }

    @Test
    void getWorkspaceFile_returnsOwnedAttachmentContent() throws IOException {
        Path tempDir = Files.createTempDirectory("attach-download");
        Path tempFile = tempDir.resolve("download.png");
        byte[] expected = "image-data".getBytes();
        Files.write(tempFile, expected);

        MultiValueMap<String, Object> body = new LinkedMultiValueMap<>();
        body.add("files", new FileSystemResource(tempFile));
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(authToken);
        headers.setContentType(MediaType.MULTIPART_FORM_DATA);
        ResponseEntity<Map> uploadResponse = restClient.exchange(
                baseUrl + "/api/v1/sessions/" + sessionId + "/attachments",
                HttpMethod.POST, new HttpEntity<>(body, headers), Map.class);
        Map<String, Object> uploaded = (Map<String, Object>)
                ((List<?>) uploadResponse.getBody().get("success")).get(0);

        ResponseEntity<byte[]> response = restClient.exchange(
                baseUrl + uploaded.get("url"), HttpMethod.GET,
                new HttpEntity<>(authHeaders()), byte[].class);

        assertEquals(HttpStatus.OK, response.getStatusCode());
        assertEquals(MediaType.IMAGE_PNG, response.getHeaders().getContentType());
        assertArrayEquals(expected, response.getBody());
    }

    @Test
    void deleteAttachment_removesFileAndMetadata() throws IOException {
        Path tempDir = Files.createTempDirectory("attach");
        Path tempFile = tempDir.resolve("del.jpg");
        Files.write(tempFile, "image".getBytes());

        MultiValueMap<String, Object> body = new LinkedMultiValueMap<>();
        body.add("files", new FileSystemResource(tempFile));

        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(authToken);
        headers.setContentType(MediaType.MULTIPART_FORM_DATA);
        HttpEntity<MultiValueMap<String, Object>> uploadRequest = new HttpEntity<>(body, headers);

        ResponseEntity<Map> uploadResponse = restClient.exchange(
                baseUrl + "/api/v1/sessions/" + sessionId + "/attachments",
                HttpMethod.POST, uploadRequest, Map.class);
        Map<String, Object> file = (Map<String, Object>) ((List<?>) uploadResponse.getBody().get("success")).get(0);
        String fileId = (String) file.get("id");
        assertEquals("active", fileStorageService.find(UUID.fromString(fileId))
                .orElseThrow().status());

        ResponseEntity<Map> response = restClient.exchange(
                baseUrl + "/api/v1/sessions/" + sessionId + "/attachments/" + fileId,
                HttpMethod.DELETE, new HttpEntity<>(authHeaders()), Map.class);

        assertEquals(HttpStatus.OK, response.getStatusCode());
        assertEquals(fileId, response.getBody().get("deleted"));
        assertEquals("deleted", fileStorageService.find(UUID.fromString(fileId))
                .orElseThrow().status());
    }

    @Test
    void attachmentMetadata_rejectsDifferentSessionOwner() {
        FileStorageService.ChatAttachment owned = ChatAttachmentTestData.textDraft(
                fileStorageService, fileBindingService,
                UUID.fromString(userId), UUID.fromString(workspaceId),
                UUID.fromString(sessionId), "owned.txt");

        String otherEmail = "attach-other-" + UUID.randomUUID().toString().substring(0, 8) + "@test.com";
        restClient.postForEntity(baseUrl + "/api/v1/auth/register",
                new RegisterRequest(otherEmail, TestDataFactory.PASSWORD, "Other"), AuthResponse.class);
        User other = userRepository.findByEmail(otherEmail).orElseThrow();
        workspaceFixture.bindWorkspaceRole(workspaceId, other.getId().toString(), WorkspaceRole.MEMBER);
        String otherToken = jwtTokenProvider.createAccessToken(other.getId().toString(), otherEmail, "USER", workspaceId, 0);

        ResponseEntity<Map> response = restClient.exchange(
                baseUrl + "/api/v1/sessions/" + sessionId + "/attachments/" + owned.fileId(),
                HttpMethod.GET, new HttpEntity<>(authHeaders(otherToken)), Map.class);

        assertEquals(HttpStatus.NOT_FOUND, response.getStatusCode());
    }

    @Test
    void uploadAttachments_withoutAuth_returns401() {
        ResponseEntity<Map> response = restClient.postForEntity(
                baseUrl + "/api/v1/sessions/" + sessionId + "/attachments",
                new LinkedMultiValueMap<>(), Map.class);
        assertEquals(HttpStatus.UNAUTHORIZED, response.getStatusCode());
    }

    private HttpHeaders authHeaders() {
        return authHeaders(authToken);
    }

    private HttpHeaders authHeaders(String token) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(token);
        return headers;
    }
}
