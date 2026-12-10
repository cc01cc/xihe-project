package com.cc01cc.p.xihe.cp.files;

import com.cc01cc.p.xihe.cp.AbstractIntegrationTest;
import com.cc01cc.p.xihe.cp.auth.AuthResponse;
import com.cc01cc.p.xihe.cp.auth.RegisterRequest;
import com.cc01cc.p.xihe.cp.config.JwtTokenProvider;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.workspace.entity.Workspace;
import com.cc01cc.p.xihe.cp.integration.TestDataFactory;
import com.cc01cc.p.xihe.cp.integration.WorkspaceFixture;
import com.cc01cc.p.xihe.cp.chat.repository.SessionRepository;
import com.cc01cc.p.xihe.cp.auth.repository.UserRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Real PostgreSQL and HTTP coverage for concurrent partial-success attachment quota handling. */
class ChatAttachmentQuotaConcurrentHttpTest extends AbstractIntegrationTest {

    private static final long OWNER_QUOTA_BYTES = 10;
    private static final byte[] FIRST_FILE = "AAAAAAAA".getBytes(StandardCharsets.UTF_8);
    private static final byte[] SECOND_FILE = "BBBBBBBB".getBytes(StandardCharsets.UTF_8);
    private static final Path ATTACHMENT_ROOT = createAttachmentRoot();

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private SessionRepository sessionRepository;

    @Autowired
    private WorkspaceFixture workspaceFixture;

    @Autowired
    private JwtTokenProvider jwtTokenProvider;

    @DynamicPropertySource
    static void configureAttachmentRoot(DynamicPropertyRegistry registry) {
        registry.add("XIHE_FILES_BASE_PATH", ATTACHMENT_ROOT::toString);
    }

    @Test
    void concurrentBatchUploadsReturnHttpOkWithOneQuotaFailureAndPersistOneFile()
            throws Exception {
        Fixture fixture = createFixture();
        setBlobQuota(OWNER_QUOTA_BYTES);

        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<ResponseEntity<Map>> first = pool.submit(
                    () -> uploadAfterGate(ready, start, fixture, "race-a.txt", FIRST_FILE));
            Future<ResponseEntity<Map>> second = pool.submit(
                    () -> uploadAfterGate(ready, start, fixture, "race-b.txt", SECOND_FILE));

            assertTrue(ready.await(10, TimeUnit.SECONDS),
                    "both HTTP upload workers should reach the start gate");
            start.countDown();

            ResponseEntity<Map> firstResponse = first.get(30, TimeUnit.SECONDS);
            ResponseEntity<Map> secondResponse = second.get(30, TimeUnit.SECONDS);

            assertEquals(HttpStatus.OK, firstResponse.getStatusCode());
            assertEquals(HttpStatus.OK, secondResponse.getStatusCode());

            Map<?, ?> firstBody = firstResponse.getBody();
            Map<?, ?> secondBody = secondResponse.getBody();
            assertNotNull(firstBody);
            assertNotNull(secondBody);
            List<?> firstSuccess = (List<?>) firstBody.get("success");
            List<?> secondSuccess = (List<?>) secondBody.get("success");
            List<?> firstFailed = (List<?>) firstBody.get("failed");
            List<?> secondFailed = (List<?>) secondBody.get("failed");
            assertNotNull(firstSuccess);
            assertNotNull(secondSuccess);
            assertNotNull(firstFailed);
            assertNotNull(secondFailed);
            assertEquals(1, firstSuccess.size() + firstFailed.size());
            assertEquals(1, secondSuccess.size() + secondFailed.size());
            assertEquals(1, firstSuccess.size() + secondSuccess.size(),
                    "exactly one request should persist its file");
            assertEquals(1, firstFailed.size() + secondFailed.size(),
                    "the other request should report its per-file quota failure");

            Map<?, ?> failure = (Map<?, ?>) (firstFailed.isEmpty()
                    ? secondFailed.getFirst() : firstFailed.getFirst());
            String reason = String.valueOf(failure.get("reason"));
            assertTrue(reason.contains("PRINCIPAL_QUOTA_EXCEEDED"), reason);
            assertTrue(reason.contains("maxBlobBytesPerUser"), reason);

            UUID ownerId = fixture.userId();
            assertEquals(1L, jdbc.queryForObject(
                    "SELECT count(*) FROM files WHERE owner_user_id = ?",
                    Long.class, ownerId));
            assertEquals(1L, jdbc.queryForObject(
                    "SELECT count(*) FROM blob_objects", Long.class));
            assertEquals(1L, jdbc.queryForObject(
                    "SELECT count(*) FROM session_draft_files WHERE session_id = ?",
                    Long.class, fixture.sessionId()));
        } finally {
            start.countDown();
            pool.shutdownNow();
        }
    }

    private ResponseEntity<Map> uploadAfterGate(
            CountDownLatch ready,
            CountDownLatch start,
            Fixture fixture,
            String filename,
            byte[] content) throws InterruptedException {
        ready.countDown();
        if (!start.await(10, TimeUnit.SECONDS)) {
            throw new IllegalStateException("HTTP upload start gate timed out");
        }

        MultiValueMap<String, Object> body = new LinkedMultiValueMap<>();
        body.add("files", new ByteArrayResource(content) {
            @Override
            public String getFilename() {
                return filename;
            }
        });

        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(fixture.token());
        headers.setContentType(MediaType.MULTIPART_FORM_DATA);
        return restClient.exchange(
                url("/api/v1/sessions/" + fixture.sessionId() + "/attachments"),
                HttpMethod.POST,
                new HttpEntity<>(body, headers),
                Map.class);
    }

    private Fixture createFixture() {
        String email = "attach-quota-" + UUID.randomUUID() + "@test.com";
        ResponseEntity<AuthResponse> registration = restClient.postForEntity(
                url("/api/v1/auth/register"),
                new RegisterRequest(email, TestDataFactory.PASSWORD, "AttachQuota"),
                AuthResponse.class);
        assertNotNull(registration.getBody());

        User user = userRepository.findByEmail(email).orElseThrow();
        Workspace workspace = workspaceFixture.createOwnedWorkspace(
                "attach-quota-ws-" + UUID.randomUUID(), user.getId().toString());
        UUID sessionId = UUID.randomUUID();
        Session session = ChatAttachmentTestData.sessionWithConfigSnapshot(
                workspace.getId().toString(), user.getId().toString(),
                sessionId, "Concurrent attachment quota test");
        sessionRepository.save(session);

        String token = jwtTokenProvider.createAccessToken(
                user.getId().toString(), email, "USER", workspace.getId().toString(), 0);
        return new Fixture(user.getId(), sessionId, token);
    }

    private void setBlobQuota(long quotaBytes) {
        jdbc.update("DELETE FROM config WHERE layer = 'instance'"
                + " AND domain = 'multiuser-policy' AND config_key = 'maxBlobBytesPerUser'");
        jdbc.update("INSERT INTO config (id, layer, domain, config_key, config_value,"
                        + " updated_by, updated_at, created_at)"
                        + " VALUES (?, 'instance', 'multiuser-policy', 'maxBlobBytesPerUser',"
                        + " ?, 'test', now(), now())",
                UUID.randomUUID(), Long.toString(quotaBytes));
    }

    private static Path createAttachmentRoot() {
        try {
            Path root = Files.createTempDirectory("xihe-attachment-quota-http");
            ChatAttachmentTestData.ensureBlobRoot(root);
            return root;
        } catch (IOException e) {
            throw new IllegalStateException("Could not create the test blob root", e);
        }
    }

    private record Fixture(UUID userId, UUID sessionId, String token) {
    }
}
