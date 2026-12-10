package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.integration.WorkspaceFixture;

import com.cc01cc.p.xihe.cp.AbstractH2Test;
import com.cc01cc.p.xihe.cp.auth.AuthResponse;
import com.cc01cc.p.xihe.cp.auth.RegisterRequest;
import com.cc01cc.p.xihe.cp.config.JwtTokenProvider;
import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
import com.cc01cc.p.xihe.cp.checkpoint.entity.RunCheckpoint;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.workspace.entity.Workspace;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceRoot;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceRole;
import com.cc01cc.p.xihe.cp.integration.TestDataFactory;
import com.cc01cc.p.xihe.cp.chat.repository.ChatRunRepository;
import com.cc01cc.p.xihe.cp.checkpoint.repository.RunCheckpointRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionRepository;
import com.cc01cc.p.xihe.cp.auth.repository.UserRepository;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceRepository;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceRootRepository;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.ClientHttpResponse;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.client.DefaultResponseErrorHandler;
import com.cc01cc.p.xihe.cp.support.TestRestClient;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Workspace-level slice routes over a real CP application and a Runtime stub. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class RunCheckpointControllerTest extends AbstractH2Test {

    private static final String SLICE_REF = "refs/xihe/slices/1757980000000-ab12cd";
    private static final String RAW_REQUEST_MARKER = "secret-revert-request-marker";

    /** PLAN-0641 M4 T5.2: a child root declared after the seeded slice was captured. */
    private static final String CHILD_ROOT_ID = "66666666-6666-4666-8666-666666666666";

    @Autowired
    private UserRepository userRepository;
    @Autowired
    private WorkspaceRepository workspaceRepository;
    @Autowired
    private WorkspaceFixture workspaceFixture;
    @Autowired
    private SessionRepository sessionRepository;
    @Autowired
    private ChatRunRepository chatRunRepository;
    @Autowired
    private RunCheckpointRepository checkpointRepository;

    @Autowired
    private com.cc01cc.p.xihe.cp.audit.repository.AuditLogRepository auditLogRepository;
    @Autowired
    private WorkspaceRootRepository workspaceRootRepository;
    @Autowired
    private JwtTokenProvider jwtTokenProvider;
    @LocalServerPort
    private int serverPort;

    private static HttpServer runtimeServer;
    private static final Map<String, AtomicReference<StubResponse>> RESPONSES = new ConcurrentHashMap<>();
    private static final Map<String, AtomicInteger> CALLS = new ConcurrentHashMap<>();
    private static final AtomicReference<String> CLEANUP_BODY = new AtomicReference<>("");

    private record StubResponse(int status, String body, String contentType) {}

    @DynamicPropertySource
    static void configureProperties(DynamicPropertyRegistry registry) {
        try {
            runtimeServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            runtimeServer.createContext("/", exchange -> {
                String key = routeKey(exchange.getRequestURI().getPath());
                CALLS.computeIfAbsent(key, ignored -> new AtomicInteger()).incrementAndGet();
                if ("cleanup".equals(key)) {
                    CLEANUP_BODY.set(new String(exchange.getRequestBody().readAllBytes(),
                            StandardCharsets.UTF_8));
                }
                StubResponse response = RESPONSES.getOrDefault(key,
                        new AtomicReference<>(json(404, "{\"code\":\"CHECKPOINT_NOT_FOUND\"}"))).get();
                byte[] bytes = response.body() == null
                        ? new byte[0] : response.body().getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", response.contentType());
                exchange.sendResponseHeaders(response.status(), bytes.length);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(bytes);
                }
            });
            runtimeServer.start();
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
        registry.add("cp.mcp.runtime-url",
                () -> "http://127.0.0.1:" + runtimeServer.getAddress().getPort());
    }

    @AfterAll
    static void stopRuntimeServer() {
        if (runtimeServer != null) {
            runtimeServer.stop(0);
        }
    }

    private static String routeKey(String path) {
        if (path.endsWith("/revert/preview")) {
            return "preview";
        }
        if (path.endsWith("/revert")) {
            return "revert";
        }
        if (path.endsWith("/blob")) {
            return "blob";
        }
        if (path.endsWith("/git-status")) {
            return "git-status";
        }
        if (path.endsWith("/checkpoints/gc")) {
            return "gc";
        }
        if (path.endsWith("/checkpoints/cleanup")) {
            return "cleanup";
        }
        return "other";
    }

    private static StubResponse json(int status, String body) {
        return new StubResponse(status, body, "application/json");
    }

    private static StubResponse text(String body) {
        return new StubResponse(200, body, "text/plain; charset=utf-8");
    }

    private String authToken;
    private String userId;
    private String workspaceId;
    private String sessionId;
    private String runId;
    private String workspaceHostPath;

    @BeforeEach
    void setUpCheckpointFixtures() {
        RESPONSES.clear();
        CALLS.clear();
        CLEANUP_BODY.set("");

        String email = "cp-ctrl-" + UUID.randomUUID().toString().substring(0, 8) + "@test.com";
        ResponseEntity<AuthResponse> reg = restClient.postForEntity(
                baseUrl + "/api/v1/auth/register",
                new RegisterRequest(email, TestDataFactory.PASSWORD, "CheckpointCtrl"),
                AuthResponse.class);
        User user = userRepository.findByEmail(email).orElseThrow();
        userId = user.getId().toString();
        Workspace workspace = workspaceFixture.createOwnedWorkspace("cp-test-workspace", userId);
        workspaceId = workspace.getId().toString();
        workspaceHostPath = workspace.getHostPath();
        workspaceFixture.bindWorkspaceRole(workspaceId, userId, WorkspaceRole.OWNER);
        authToken = jwtTokenProvider.createAccessToken(userId, email, "USER", workspaceId, 0);

        sessionId = UUID.randomUUID().toString();
        Session session = new Session(workspaceId, userId, "Checkpoint Test");
        session.setId(UUID.fromString(sessionId));
        sessionRepository.save(session);

        runId = UUID.randomUUID().toString();
        ChatRun run = new ChatRun(runId, sessionId, userId, workspaceId, "idem-" + runId, "hash",
                "openai", "gpt-test", "none", "succeeded");
        run.setTerminalOutcome("success");
        chatRunRepository.save(run);
    }

    private HttpHeaders authHeaders() {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(authToken);
        headers.setContentType(MediaType.APPLICATION_JSON);
        return headers;
    }

    private ResponseEntity<Map> get(String path) {
        return restClient.exchange(url(path), HttpMethod.GET,
                new HttpEntity<>(authHeaders()), Map.class);
    }

    private ResponseEntity<List> getList(String path) {
        return restClient.exchange(url(path), HttpMethod.GET,
                new HttpEntity<>(authHeaders()), List.class);
    }

    private ResponseEntity<Map> post(String path, Object body) {
        return restClient.exchange(url(path), HttpMethod.POST,
                new HttpEntity<>(body, authHeaders()), Map.class);
    }

    private int calls(String key) {
        AtomicInteger counter = CALLS.get(key);
        return counter == null ? 0 : counter.get();
    }

    private RunCheckpoint seedCheckpoint(String state) {
        return seedCheckpoint(state, SLICE_REF, runId);
    }

    private RunCheckpoint seedCheckpoint(String state, String sliceRef, String sourceRunId) {
        // task-2088: the row must point at the real default root, not at the workspace id.
        String rootId = workspaceRootRepository
                .findByWorkspaceIdAndDeletedAtIsNullOrderByPositionAsc(UUID.fromString(workspaceId))
                .getFirst().getId().toString();
        return seedCheckpoint(state, sliceRef, sourceRunId, rootId);
    }

    private RunCheckpoint seedCheckpoint(String state, String sliceRef, String sourceRunId,
                                         String rootId) {
        RunCheckpoint row = new RunCheckpoint();
        row.setId(UUID.randomUUID());
        row.setSourceRunId(sourceRunId);
        row.setSourceSessionId(sessionId);
        row.setWorkspaceId(workspaceId);
        row.setRootId(rootId);
        row.setSliceRef(sliceRef);
        row.setCapturedAt(Instant.parse("2026-09-15T00:00:00Z"));
        row.setPredecessorRef("refs/xihe/slices/1757900000000-998877");
        row.setState(state);
        row.setChangedFiles("[{\"status\":\"M\",\"path\":\"src/a.txt\"}]");
        row.setOpaqueNestedRepos("[\"vendor/lib\"]");
        row.setCreatedAt(Instant.now());
        row.setUpdatedAt(Instant.now());
        return checkpointRepository.save(row);
    }

    private String previewBody() {
        return "{\"sliceRef\":\"" + SLICE_REF + "\","
                + "\"counts\":{\"restore\":2,\"delete\":1,\"typeConflict\":1},\"entries\":["
                + "{\"path\":\"src/a.txt\",\"action\":\"restore\",\"state\":\"planned\"},"
                + "{\"path\":\"c.txt\",\"action\":\"restore\",\"state\":\"typeConflict\","
                + "\"reason\":\"TYPE_CHANGED\"}],\"truncated\":false,"
                + "\"opaqueNestedRepos\":[\"vendor/lib\"]}";
    }

    private String revertBody() {
        return "{\"sliceRef\":\"" + SLICE_REF + "\","
                + "\"counts\":{\"restored\":2,\"deleted\":1,\"failed\":0},"
                + "\"entries\":[{\"path\":\"src/a.txt\",\"outcome\":\"restored\"}],"
                + "\"durationMs\":42,\"suspects\":[]}";
    }

    @Test
    void checkpointListReturnsSliceProjectionAndOmitsExpiredRows() {
        seedCheckpoint(RunCheckpoint.STATE_CAPTURED);
        seedCheckpoint(RunCheckpoint.STATE_EXPIRED, "refs/xihe/slices/1757980000001-expired",
                UUID.randomUUID().toString());

        ResponseEntity<List> response = getList("/api/v1/workspaces/" + workspaceId + "/checkpoints");

        assertEquals(HttpStatus.OK, response.getStatusCode());
        assertEquals(1, response.getBody().size());
        Map<?, ?> view = (Map<?, ?>) response.getBody().get(0);
        assertEquals(SLICE_REF, view.get("sliceRef"));
        assertEquals("2026-09-15T00:00:00Z", view.get("capturedAt"));
        assertEquals(runId, view.get("sourceRunId"));
        assertEquals(sessionId, view.get("sourceSessionId"));
        assertEquals("refs/xihe/slices/1757900000000-998877", view.get("predecessorRef"));
        assertEquals(List.of("vendor/lib"), view.get("opaqueNestedRepos"));
        assertEquals(false, view.get("truncated"));
    }

    @Test
    void previewRequiresSliceRefAndRejectsOldFields() {
        ResponseEntity<Map> missing = post("/api/v1/workspaces/" + workspaceId
                + "/checkpoints/revert/preview", Map.of());
        assertEquals(HttpStatus.BAD_REQUEST, missing.getStatusCode());
        assertEquals("CHECKPOINT_INVALID_REQUEST", missing.getBody().get("code"));

        ResponseEntity<Map> legacy = post("/api/v1/workspaces/" + workspaceId
                + "/checkpoints/revert/preview", Map.of("sliceRef", SLICE_REF, "baseRef", "old"));
        assertEquals(HttpStatus.BAD_REQUEST, legacy.getStatusCode());
        assertEquals(0, calls("preview"));
    }

    @Test
    void previewPassesSliceRefAndOpaqueNestedRepos() {
        seedCheckpoint(RunCheckpoint.STATE_CAPTURED);
        RESPONSES.put("preview", new AtomicReference<>(json(200, previewBody())));

        ResponseEntity<Map> response = post("/api/v1/workspaces/" + workspaceId
                + "/checkpoints/revert/preview", Map.of("sliceRef", SLICE_REF));

        assertEquals(HttpStatus.OK, response.getStatusCode());
        assertEquals(SLICE_REF, response.getBody().get("sliceRef"));
        assertEquals(false, response.getBody().get("truncated"));
        assertEquals(List.of("vendor/lib"), response.getBody().get("opaqueNestedRepos"));
        assertEquals(1, calls("preview"));
    }

    @Test
    void revertUsesWorkspaceSliceAndTypeAcknowledgements() {
        seedCheckpoint(RunCheckpoint.STATE_CAPTURED);
        RESPONSES.put("revert", new AtomicReference<>(json(200, revertBody())));

        ResponseEntity<Map> response = post("/api/v1/workspaces/" + workspaceId + "/checkpoints/revert",
                Map.of("sliceRef", SLICE_REF, "acknowledgeTypeChanges", List.of(RAW_REQUEST_MARKER)));

        assertEquals(HttpStatus.OK, response.getStatusCode());
        assertEquals(SLICE_REF, response.getBody().get("sliceRef"));
        assertEquals(1, calls("revert"));
        RunCheckpoint row = checkpointRepository.findByWorkspaceIdAndSliceRef(workspaceId, SLICE_REF).orElseThrow();
        assertEquals(RunCheckpoint.REVERT_ROLLED_BACK, row.getRevertState());
        assertEquals(1, row.getRevertAttemptCount());
        assertFalse(row.getRevertSummary().contains(RAW_REQUEST_MARKER));

    }

    @Test
    void revertRejectsOldAcknowledgementFields() {
        seedCheckpoint(RunCheckpoint.STATE_CAPTURED);

        ResponseEntity<Map> response = post("/api/v1/workspaces/" + workspaceId + "/checkpoints/revert",
                Map.of("sliceRef", SLICE_REF, "acknowledgeConflicts", List.of("a.txt")));

        assertEquals(HttpStatus.BAD_REQUEST, response.getStatusCode());
        assertEquals(0, calls("revert"));
    }

    @Test
    void revertRefusesDirtyUndeclaredNestedRepoWithForceHint() {
        // PLAN-0641 M3 T4.2: the Runtime answers 409 NESTED_REPO_DIRTY with the repo roots;
        // the CP passes code + nestedRepos through so the UI can offer force=true.
        seedCheckpoint(RunCheckpoint.STATE_CAPTURED);
        RESPONSES.put("revert", new AtomicReference<>(json(409,
                "{\"code\":\"NESTED_REPO_DIRTY\",\"nestedRepos\":[\"vendor/lib\"]}")));

        ResponseEntity<Map> response = post("/api/v1/workspaces/" + workspaceId + "/checkpoints/revert",
                Map.of("sliceRef", SLICE_REF, "acknowledgeTypeChanges", List.of("a.txt")));

        assertEquals(HttpStatus.CONFLICT, response.getStatusCode());
        assertEquals("NESTED_REPO_DIRTY", response.getBody().get("code"));
        assertEquals(List.of("vendor/lib"), response.getBody().get("nestedRepos"));
        assertEquals(1, calls("revert"));
        RunCheckpoint row = checkpointRepository.findByWorkspaceIdAndSliceRef(workspaceId, SLICE_REF)
                .orElseThrow();
        assertEquals(RunCheckpoint.REVERT_NONE, row.getRevertState(), "a gated revert leaves the row untouched");
    }

    @Test
    void revertRefusesUnacknowledgedHeadDriftWithNestedRepos() {
        // Ruling (a): every head-drifted repo must be listed in acknowledgeNestedRepos.
        seedCheckpoint(RunCheckpoint.STATE_CAPTURED);
        RESPONSES.put("revert", new AtomicReference<>(json(409,
                "{\"code\":\"NESTED_REPO_UNCONFIRMED\",\"nestedRepos\":[\"vendor/lib\"]}")));

        ResponseEntity<Map> response = post("/api/v1/workspaces/" + workspaceId + "/checkpoints/revert",
                Map.of("sliceRef", SLICE_REF, "acknowledgeTypeChanges", List.of(),
                        "acknowledgeNestedRepos", List.of("vendor/lib")));

        assertEquals(HttpStatus.CONFLICT, response.getStatusCode(), String.valueOf(response.getBody()));
        assertEquals("NESTED_REPO_UNCONFIRMED", response.getBody().get("code"));
        assertEquals(List.of("vendor/lib"), response.getBody().get("nestedRepos"));
        assertEquals(1, calls("revert"));
    }

    @Test
    void forcedRevertOverDirtyNestedRepoPassesAndWritesTheForceAuditRow() {
        // T4.2: force overrides the dirty gate; the cross-root impact travels in the body and
        // the forced decision is durably audited with the repo roots (never file content).
        seedCheckpoint(RunCheckpoint.STATE_CAPTURED);
        RESPONSES.put("revert", new AtomicReference<>(json(200,
                "{\"sliceRef\":\"" + SLICE_REF + "\","
                        + "\"counts\":{\"restored\":1,\"deleted\":0,\"failed\":0},"
                        + "\"entries\":[{\"path\":\"vendor/lib/a.txt\",\"outcome\":\"restored\"}],"
                        + "\"durationMs\":7,\"suspects\":[],"
                        + "\"nestedRepoAffected\":[{\"repoPath\":\"vendor/lib\",\"kind\":\"git\","
                        + "\"dirty\":true,\"headMoved\":false}]}")));

        ResponseEntity<Map> response = post("/api/v1/workspaces/" + workspaceId + "/checkpoints/revert",
                Map.of("sliceRef", SLICE_REF, "acknowledgeTypeChanges", List.of(), "force", true));

        assertEquals(HttpStatus.OK, response.getStatusCode(), String.valueOf(response.getBody()));
        List<?> affected = (List<?>) response.getBody().get("nestedRepoAffected");
        assertEquals(1, affected.size());
        assertEquals("vendor/lib", ((Map<?, ?>) affected.get(0)).get("repoPath"));
        assertTrue(String.valueOf(response.getBody().get("descendantsAffected")).contains("[]"),
                "a single-root revert has no cross-root descendants");
        List<com.cc01cc.p.xihe.cp.audit.entity.AuditLog> auditRows = auditLogRepository
                .findByWorkspaceIdOrderByCreatedAtDesc(workspaceId).stream()
                .filter(row -> "nested_repo_force_revert".equals(row.getAction()))
                .toList();
        assertEquals(1, auditRows.size(), "the forced revert must leave exactly one audit row");
        String detail = auditRows.get(0).getDetails();
        assertTrue(detail.contains("repos=[vendor/lib]"), "audit detail lists the dirty repo roots: " + detail);
        assertTrue(detail.contains("sliceRef=" + SLICE_REF), "audit detail names the slice");
    }

    /** Seeds the primary root row plus one child root declared under it (both active). */
    private void seedPrimaryAndChildRoots() {
        workspaceRootRepository.saveAndFlush(new WorkspaceRoot(UUID.fromString(workspaceId),
                UUID.fromString(workspaceId), 0, workspaceHostPath, "user:" + userId));
        workspaceRootRepository.saveAndFlush(new WorkspaceRoot(UUID.fromString(CHILD_ROOT_ID),
                UUID.fromString(workspaceId), 1, workspaceHostPath + "/vendor/lib",
                "user:" + userId));
    }

    @Test
    void revertRefusesALegacySliceCapturedBeforeAChildRootWasDeclared() {
        // PLAN-0641 M4 T5.2 / B4=(a): the slice predates the child declaration, so this root's
        // shadow slice still carries the child path flat; a restore would write into the child
        // root's host directory. The gate answers before any Runtime call and lists the roots.
        seedCheckpoint(RunCheckpoint.STATE_CAPTURED);
        seedPrimaryAndChildRoots();

        ResponseEntity<Map> response = post("/api/v1/workspaces/" + workspaceId
                + "/checkpoints/revert",
                Map.of("sliceRef", SLICE_REF, "acknowledgeTypeChanges", List.of()));

        assertEquals(HttpStatus.CONFLICT, response.getStatusCode(),
                String.valueOf(response.getBody()));
        assertEquals("CROSS_ROOT_LEGACY_SLICE", response.getBody().get("code"));
        List<?> legacyRoots = (List<?>) response.getBody().get("legacyRoots");
        assertEquals(1, legacyRoots.size(), String.valueOf(response.getBody()));
        Map<?, ?> child = (Map<?, ?>) legacyRoots.get(0);
        assertEquals(CHILD_ROOT_ID, child.get("rootId"));
        assertEquals("vendor/lib", child.get("path"));
        assertEquals(0, calls("revert"), "the CP-side boundary gate never reaches Runtime");
        RunCheckpoint row = checkpointRepository.findByWorkspaceIdAndSliceRef(workspaceId, SLICE_REF)
                .orElseThrow();
        assertEquals(RunCheckpoint.REVERT_NONE, row.getRevertState(),
                "a refused legacy slice leaves the bookkeeping untouched");
    }

    @Test
    void revertAllowsASliceCapturedAfterTheChildRootDeclaration() {
        // Same root set, but the slice is captured strictly after the declaration: the parent
        // capture already excluded the child path, so the restore is a normal per-root revert.
        seedCheckpoint(RunCheckpoint.STATE_CAPTURED);
        seedPrimaryAndChildRoots();
        RunCheckpoint row = checkpointRepository.findByWorkspaceIdAndSliceRef(workspaceId, SLICE_REF)
                .orElseThrow();
        row.setCapturedAt(Instant.now().plusSeconds(3600));
        checkpointRepository.saveAndFlush(row);
        RESPONSES.put("revert", new AtomicReference<>(json(200, revertBody())));

        ResponseEntity<Map> response = post("/api/v1/workspaces/" + workspaceId
                + "/checkpoints/revert",
                Map.of("sliceRef", SLICE_REF, "acknowledgeTypeChanges", List.of()));

        assertEquals(HttpStatus.OK, response.getStatusCode(), String.valueOf(response.getBody()));
        assertEquals(1, calls("revert"));
    }

    @Test
    void blobUsesSliceRefQueryAndMapsRuntimeErrors() {
        seedCheckpoint(RunCheckpoint.STATE_CAPTURED);
        RESPONSES.put("blob", new AtomicReference<>(text("file contents")));

        ResponseEntity<String> ok = restClient.exchange(
                url("/api/v1/workspaces/" + workspaceId + "/checkpoints/blob?path=src/a.txt&sliceRef="
                        + SLICE_REF),
                HttpMethod.GET, new HttpEntity<>(authHeaders()), String.class);
        assertEquals(HttpStatus.OK, ok.getStatusCode());
        assertEquals("file contents", ok.getBody());
        assertTrue(String.valueOf(ok.getHeaders().getContentType()).contains("text/plain"));

        RESPONSES.put("blob", new AtomicReference<>(json(404, "{\"code\":\"CHECKPOINT_NOT_FOUND\"}")));
        ResponseEntity<Map> missing = get("/api/v1/workspaces/" + workspaceId
                + "/checkpoints/blob?path=gone.txt&sliceRef=" + SLICE_REF);
        assertEquals(HttpStatus.NOT_FOUND, missing.getStatusCode());
        assertEquals("CHECKPOINT_NOT_FOUND", missing.getBody().get("code"));
    }

    @Test
    void existingWorkspaceGitStatusAndRetentionRoutesRemainAvailable() {
        seedCheckpoint(RunCheckpoint.STATE_CAPTURED);
        seedCheckpoint(RunCheckpoint.STATE_DEGRADED, "refs/xihe/slices/2-cdef",
                UUID.randomUUID().toString());
        RESPONSES.put("git-status", new AtomicReference<>(json(200,
                "{\"isRepository\":true,\"entries\":[{\"status\":\"M\",\"path\":\"a.txt\"}]}")));

        ResponseEntity<Map> status = get("/api/v1/workspaces/" + workspaceId + "/git-status");
        ResponseEntity<Map> retention = get("/api/v1/workspaces/" + workspaceId + "/checkpoints/retention");

        assertEquals(HttpStatus.OK, status.getStatusCode());
        assertEquals(true, status.getBody().get("isRepository"));
        assertEquals(1, ((List<?>) status.getBody().get("entries")).size());
        assertEquals(HttpStatus.OK, retention.getStatusCode());
        assertEquals(2, retention.getBody().get("currentRuns"));
        assertEquals(2L, ((Number) retention.getBody().get("currentRefs")).longValue());
    }

    @Test
    void cleanupRequiresConfirmationAndDeletesProjectionAfterRuntimeSuccess() {
        seedCheckpoint(RunCheckpoint.STATE_CAPTURED);
        RESPONSES.put("cleanup", new AtomicReference<>(json(200, "{\"removed\":true}")));

        ResponseEntity<Map> missingAck = post("/api/v1/workspaces/" + workspaceId
                + "/checkpoints/cleanup", Map.of("acknowledge", false));
        assertEquals(HttpStatus.BAD_REQUEST, missingAck.getStatusCode());
        assertEquals(0, calls("cleanup"));

        ResponseEntity<Map> response = post("/api/v1/workspaces/" + workspaceId
                + "/checkpoints/cleanup", Map.of("acknowledge", true));
        assertEquals(HttpStatus.OK, response.getStatusCode());
        assertEquals(true, response.getBody().get("removed"));
        assertEquals(1, calls("cleanup"));
        assertEquals(0, checkpointRepository.countByWorkspaceId(workspaceId));
    }

    @Test
    void cleanupPassesEveryDistinctRootIdBeforeDeletingTheProjection() {
        RunCheckpoint primary = seedCheckpoint(RunCheckpoint.STATE_CAPTURED);
        seedCheckpoint(RunCheckpoint.STATE_CAPTURED,
                "refs/xihe/slices/1757980000001-child", UUID.randomUUID().toString(),
                CHILD_ROOT_ID);
        RESPONSES.put("cleanup", new AtomicReference<>(json(200, "{\"removed\":true}")));

        ResponseEntity<Map> response = post("/api/v1/workspaces/" + workspaceId
                + "/checkpoints/cleanup", Map.of("acknowledge", true));

        assertEquals(HttpStatus.OK, response.getStatusCode());
        assertTrue(CLEANUP_BODY.get().contains(primary.getRootId()),
                "default root is in the Runtime request: " + CLEANUP_BODY.get());
        assertTrue(CLEANUP_BODY.get().contains(CHILD_ROOT_ID),
                "child root is in the Runtime request: " + CLEANUP_BODY.get());
        assertEquals(0, checkpointRepository.countByWorkspaceId(workspaceId));
    }

    @Test
    void cleanupBusyKeepsTheProjectionForRetry() {
        seedCheckpoint(RunCheckpoint.STATE_CAPTURED);
        RESPONSES.put("cleanup", new AtomicReference<>(json(409,
                "{\"code\":\"CHECKPOINT_BUSY\",\"reason\":\"capture_in_progress\"}")));

        ResponseEntity<Map> response = noErrorClient().exchange(
                url("/api/v1/workspaces/" + workspaceId + "/checkpoints/cleanup"), HttpMethod.POST,
                new HttpEntity<>(Map.of("acknowledge", true), authHeaders()), Map.class);

        assertEquals(HttpStatus.CONFLICT, response.getStatusCode());
        assertEquals(1, checkpointRepository.countByWorkspaceId(workspaceId));
    }

    @Test
    void cleanupFailureLeavesProjectionForRetry() {
        seedCheckpoint(RunCheckpoint.STATE_CAPTURED);
        RESPONSES.put("cleanup", new AtomicReference<>(json(503,
                "{\"code\":\"CHECKPOINT_UNAVAILABLE\",\"reason\":\"runtime_down\"}")));

        ResponseEntity<Map> response = noErrorClient().exchange(
                url("/api/v1/workspaces/" + workspaceId + "/checkpoints/cleanup"), HttpMethod.POST,
                new HttpEntity<>(Map.of("acknowledge", true), authHeaders()), Map.class);

        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, response.getStatusCode());
        assertEquals(1, checkpointRepository.countByWorkspaceId(workspaceId));
    }

    @Test
    void workspaceRoutesUseAccessibleWorkspaceAndRetainGc() {
        RESPONSES.put("gc", new AtomicReference<>(json(200,
                "{\"counts\":{\"deleted\":3,\"kept\":50}}")));
        ResponseEntity<Map> response = post("/api/v1/workspaces/" + workspaceId + "/checkpoints/gc", Map.of());
        assertEquals(HttpStatus.OK, response.getStatusCode());
        assertEquals(3, ((Map<?, ?>) response.getBody().get("counts")).get("deleted"));

        Workspace foreign = workspaceFixture.createOwnedWorkspace("cp-foreign-ws", UUID.randomUUID().toString());
        ResponseEntity<Map> denied = get("/api/v1/workspaces/" + foreign.getId() + "/checkpoints");
        assertEquals(HttpStatus.NOT_FOUND, denied.getStatusCode());
        assertEquals("WORKSPACE_NOT_FOUND", denied.getBody().get("code"));
        assertEquals(1, calls("gc"));
    }

    @Test
    void checkpointRoutesRequireAuthentication() {
        ResponseEntity<String> response = restClient.exchange(
                url("/api/v1/workspaces/" + workspaceId + "/checkpoints"), HttpMethod.GET,
                new HttpEntity<>(new HttpHeaders()), String.class);
        assertTrue(response.getStatusCode().is4xxClientError());
        assertFalse(response.getStatusCode().is2xxSuccessful());
    }

    private TestRestClient noErrorClient() {
        TestRestClient client = new TestRestClient();
        client.setErrorHandler(new DefaultResponseErrorHandler() {
            @Override
            public boolean hasError(ClientHttpResponse response) {
                return false;
            }
        });
        return client;
    }
}
