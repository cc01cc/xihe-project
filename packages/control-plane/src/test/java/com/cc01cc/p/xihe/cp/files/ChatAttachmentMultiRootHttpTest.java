package com.cc01cc.p.xihe.cp.files;

import com.cc01cc.p.xihe.cp.AbstractIntegrationTest;
import com.cc01cc.p.xihe.cp.auth.AuthResponse;
import com.cc01cc.p.xihe.cp.auth.RegisterRequest;
import com.cc01cc.p.xihe.cp.config.JwtTokenProvider;
import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.workspace.entity.Workspace;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceRole;
import com.cc01cc.p.xihe.cp.integration.TestDataFactory;
import com.cc01cc.p.xihe.cp.integration.WorkspaceFixture;
import com.cc01cc.p.xihe.cp.auth.repository.UserRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Real PostgreSQL/HTTP coverage for the second physical root and its fail-closed boundary. */
class ChatAttachmentMultiRootHttpTest extends AbstractIntegrationTest {

    private static final Path ROOT_BASE = createRootBase();
    private static final Path DEFAULT_ROOT = ROOT_BASE.resolve("default");
    private static final Path SECONDARY_ROOT = ROOT_BASE.resolve("secondary");
    private static final Path OFFLINE_ROOT = ROOT_BASE.resolve("secondary-offline");

    static {
        prepareRoots();
    }

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private WorkspaceFixture workspaceFixture;

    @Autowired
    private JwtTokenProvider jwtTokenProvider;

    @Autowired
    private FileStorageService fileStorageService;

    @DynamicPropertySource
    static void configureBlobRoots(DynamicPropertyRegistry registry) {
        prepareRoots();
        registry.add("XIHE_FILES_BASE_PATH", DEFAULT_ROOT::toString);
        registry.add("XIHE_BLOB_STORAGE_ROOTS", ChatAttachmentMultiRootHttpTest::rootsJson);
    }

    @AfterEach
    void resetRoots() throws IOException {
        restoreSecondary();
        clearRoot(DEFAULT_ROOT);
        clearRoot(SECONDARY_ROOT);
    }

    @Test
    void secondRootServesFullRangeAndStableEtag() throws IOException {
        Fixture fixture = fixture("multi-owner");
        byte[] payload = fixtureBytes(96);
        String fileId = upload(fixture, payload);

        FileStorageService.FileContent content =
                fileStorageService.findContent(UUID.fromString(fileId)).orElseThrow();
        assertEquals("secondary", content.storageRootId());

        ResponseEntity<byte[]> full = getFile(fileId, fixture.token(), null, null);
        assertEquals(HttpStatus.OK, full.getStatusCode());
        assertArrayEquals(payload, full.getBody());
        String etag = full.getHeaders().getFirst(HttpHeaders.ETAG);
        assertNotNull(etag);
        assertTrue(etag.matches("\"[0-9a-f]{64}\""));

        ResponseEntity<byte[]> cached = getFile(
                fileId, fixture.token(), null, "\"other\", W/" + etag);
        assertEquals(HttpStatus.NOT_MODIFIED, cached.getStatusCode());
        assertEquals(etag, cached.getHeaders().getFirst(HttpHeaders.ETAG));

        ResponseEntity<byte[]> wildcard = getFile(fileId, fixture.token(), null, "*");
        assertEquals(HttpStatus.NOT_MODIFIED, wildcard.getStatusCode());

        ResponseEntity<byte[]> ranged = getFile(
                fileId, fixture.token(), "bytes=7-18", null);
        assertEquals(HttpStatus.PARTIAL_CONTENT, ranged.getStatusCode());
        assertEquals("bytes 7-18/96",
                ranged.getHeaders().getFirst(HttpHeaders.CONTENT_RANGE));
        assertArrayEquals(slice(payload, 7, 12), ranged.getBody());
    }

    @Test
    void offlineSecondRootFailsClosedThenRecoversWithoutFallback() throws IOException {
        Fixture fixture = fixture("multi-offline");
        byte[] payload = fixtureBytes(64);
        String fileId = upload(fixture, payload);
        assertEquals("secondary", fileStorageService.findContent(UUID.fromString(fileId))
                .orElseThrow().storageRootId());

        Files.move(SECONDARY_ROOT, OFFLINE_ROOT);
        restClient.setLenientStatusHandling(true);

        ResponseEntity<byte[]> unavailable = getFile(
                fileId, fixture.token(), null, null);
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, unavailable.getStatusCode());
        assertEquals("BLOB_ROOT_UNAVAILABLE", problemBody(unavailable).get("code"));

        restoreSecondary();
        ResponseEntity<byte[]> recovered = getFile(
                fileId, fixture.token(), null, null);
        assertEquals(HttpStatus.OK, recovered.getStatusCode());
        assertArrayEquals(payload, recovered.getBody());
    }

    @Test
    void fileIsDeniedAcrossPrincipalsAndWorkspaces() throws IOException {
        Fixture owner = fixture("multi-owner-scope");
        String fileId = upload(owner, fixtureBytes(72));

        User other = registerUser("multi-other");
        Workspace otherWorkspace = workspaceFixture.createOwnedWorkspace(
                "multi-other-ws-" + UUID.randomUUID(), other.getId().toString());
        String otherToken = tokenFor(other, otherWorkspace);

        ResponseEntity<byte[]> foreignPrincipal = getFile(fileId, otherToken, null, null);
        assertEquals(HttpStatus.FORBIDDEN, foreignPrincipal.getStatusCode());
        assertEquals("FORBIDDEN", problemBody(foreignPrincipal).get("code"));

        User sameOwner = userRepository.findById(UUID.fromString(owner.userId())).orElseThrow();
        Workspace secondWorkspace = workspaceFixture.createOwnedWorkspace(
                "multi-owner-second-ws-" + UUID.randomUUID(), owner.userId());
        String secondWorkspaceToken = tokenFor(sameOwner, secondWorkspace);

        ResponseEntity<byte[]> foreignWorkspace =
                getFile(fileId, secondWorkspaceToken, null, null);
        assertEquals(HttpStatus.FORBIDDEN, foreignWorkspace.getStatusCode());
        assertEquals("FORBIDDEN", problemBody(foreignWorkspace).get("code"));
    }

    private Fixture fixture(String label) {
        User user = registerUser(label);
        Workspace workspace = workspaceFixture.createOwnedWorkspace(
                label + "-ws-" + UUID.randomUUID(), user.getId().toString());
        workspaceFixture.bindWorkspaceRole(
                workspace.getId().toString(), user.getId().toString(), WorkspaceRole.OWNER);
        return new Fixture(user.getId().toString(), tokenFor(user, workspace));
    }

    private User registerUser(String label) {
        String email = label + "-" + UUID.randomUUID().toString().substring(0, 8)
                + "@test.com";
        ResponseEntity<AuthResponse> registration = restClient.postForEntity(
                url("/api/v1/auth/register"),
                new RegisterRequest(email, TestDataFactory.PASSWORD, label),
                AuthResponse.class);
        assertNotNull(registration.getBody());
        return userRepository.findByEmail(email).orElseThrow();
    }

    private String tokenFor(User user, Workspace workspace) {
        return jwtTokenProvider.createAccessToken(
                user.getId().toString(), user.getEmail(), "USER",
                workspace.getId().toString(), 0);
    }

    private String upload(Fixture fixture, byte[] payload) {
        String sessionId = UUID.randomUUID().toString();
        MultiValueMap<String, Object> body = new LinkedMultiValueMap<>();
        body.add("files", new ByteArrayResource(payload) {
            @Override
            public String getFilename() {
                return "multi-root.txt";
            }
        });
        HttpHeaders headers = authHeaders(fixture.token());
        headers.setContentType(MediaType.MULTIPART_FORM_DATA);
        ResponseEntity<Map> response = restClient.exchange(
                url("/api/v1/sessions/" + sessionId + "/attachments"),
                HttpMethod.POST, new HttpEntity<>(body, headers), Map.class);
        assertEquals(HttpStatus.OK, response.getStatusCode());
        assertNotNull(response.getBody());
        List<?> success = (List<?>) response.getBody().get("success");
        assertNotNull(success);
        assertEquals(1, success.size());
        return String.valueOf(((Map<?, ?>) success.getFirst()).get("id"));
    }

    private ResponseEntity<byte[]> getFile(
            String fileId, String token, String range, String ifNoneMatch) {
        HttpHeaders headers = authHeaders(token);
        if (range != null) {
            headers.set(HttpHeaders.RANGE, range);
        }
        if (ifNoneMatch != null) {
            headers.set(HttpHeaders.IF_NONE_MATCH, ifNoneMatch);
        }
        return restClient.exchange(
                url("/api/v1/files/" + fileId), HttpMethod.GET,
                new HttpEntity<>(headers), byte[].class);
    }

    private static HttpHeaders authHeaders(String token) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(token);
        return headers;
    }

    private static Map<String, Object> problemBody(ResponseEntity<byte[]> response)
            throws IOException {
        assertNotNull(response.getBody());
        String json = new String(response.getBody(), StandardCharsets.UTF_8);
        return new ObjectMapper().readValue(json, new TypeReference<>() { });
    }

    private static Path createRootBase() {
        try {
            return Files.createTempDirectory("xihe-file-multi-root-http");
        } catch (IOException e) {
            throw new IllegalStateException("Could not create the blob root base", e);
        }
    }

    private static void prepareRoots() {
        ChatAttachmentTestData.ensureBlobRoot(DEFAULT_ROOT);
        ChatAttachmentTestData.ensureBlobRoot(SECONDARY_ROOT);
    }

    private static String rootsJson() {
        return "["
                + "{\"rootId\":\"default\",\"kind\":\"local\",\"path\":\""
                + jsonPath(DEFAULT_ROOT)
                + "\",\"quotaBytes\":1,\"priority\":0,\"enabled\":true},"
                + "{\"rootId\":\"secondary\",\"kind\":\"local\",\"path\":\""
                + jsonPath(SECONDARY_ROOT)
                + "\",\"quotaBytes\":2147483648,\"priority\":10,\"enabled\":true}"
                + "]";
    }

    private static String jsonPath(Path path) {
        return path.toAbsolutePath().normalize().toString().replace("\\", "/");
    }

    private static void restoreSecondary() throws IOException {
        if (Files.exists(OFFLINE_ROOT) && !Files.exists(SECONDARY_ROOT)) {
            Files.move(OFFLINE_ROOT, SECONDARY_ROOT);
        }
        prepareRoots();
    }

    private static void clearRoot(Path root) throws IOException {
        if (!Files.exists(root)) {
            return;
        }
        try (Stream<Path> paths = Files.walk(root)) {
            paths.sorted(Comparator.reverseOrder())
                    .filter(path -> !path.equals(root))
                    .forEach(path -> {
                        try {
                            Files.deleteIfExists(path);
                        } catch (IOException e) {
                            throw new IllegalStateException(
                                    "Could not clear the test blob root", e);
                        }
                    });
        }
        ChatAttachmentTestData.ensureBlobRoot(root);
    }

    private static byte[] fixtureBytes(int size) {
        byte[] data = new byte[size];
        for (int i = 0; i < size; i++) {
            data[i] = (byte) ((i * 17 + 3) & 0xff);
        }
        return data;
    }

    private static byte[] slice(byte[] source, int offset, int length) {
        byte[] result = new byte[length];
        System.arraycopy(source, offset, result, 0, length);
        return result;
    }

    private record Fixture(String userId, String token) {
    }
}
