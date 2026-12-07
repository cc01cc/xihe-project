package com.cc01cc.p.xihe.cp.instance;

import com.cc01cc.p.xihe.cp.CpApplication;
import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.config.ProblemDetailsHandler;
import com.cc01cc.p.xihe.cp.config.TenantContext;
import com.cc01cc.p.xihe.cp.integration.TestDataFactory;
import com.cc01cc.p.xihe.cp.integration.TestDatabaseProvider;
import com.cc01cc.p.xihe.cp.policy.AuthzContext;
import com.cc01cc.p.xihe.cp.policy.RequesterAuthority;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.JsonNode;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.testcontainers.DockerClientFactory;

import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;
import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * task-2031: the typed manifest face over a real Spring MVC binding.
 *
 * <p>The launcher subprocess is mocked because its own read/write behaviour is covered by
 * {@code launcher-security-behavior.test.mjs}; this class pins the CP boundary: the instance id
 * never comes from the body, missing/stale expectations are 409, unknown fields are 400 with the
 * RFC 9457 shape, and a successful write records the before/after hashes without host paths.</p>
 */
class InstanceManifestHttpTest {

    private static final String MANIFEST = "/api/v1/instance/manifest";
    private static final UUID ACTOR =
            UUID.fromString("11111111-1111-4111-8111-111111111111");
    private static final UUID INSTANCE =
            UUID.fromString("22222222-2222-4222-8222-222222222222");
    private static final String BEFORE_SHA =
            "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
    private static final String AFTER_SHA =
            "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb";
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .build();

    private static ConfigurableApplicationContext realApp;
    private static String realBaseUrl;
    private static JdbcTemplate realJdbc;
    private static AuthzContext realAuthz;
    private static Path fixtureRun;
    private static Path launcherJar;
    private static Path installDir;
    private static Path instanceRoot;
    private static Path managerDb;
    private static Path runtimeCacheRoot;

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final LauncherManifestCommand launcher = mock(LauncherManifestCommand.class);
    private final AuditLogger audit = mock(AuditLogger.class);
    private final RequesterAuthority authority = mock(RequesterAuthority.class);
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        TenantContext.setUserId(ACTOR.toString());
        mvc = MockMvcBuilders
                .standaloneSetup(new InstanceManifestController(
                        new InstanceManifestService(launcher, audit), authority, objectMapper))
                .setControllerAdvice(new ProblemDetailsHandler(5_000))
                .build();
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    @Test
    void readRequiresReadAtomAndReturnsTheTypedViewWithAStrongEtag() throws Exception {
        when(authority.holdsActionAtom("READ_INSTANCE_CONTENT")).thenReturn(false);
        mvc.perform(get(MANIFEST))
                .andExpect(status().isForbidden())
                .andExpect(content().contentTypeCompatibleWith("application/problem+json"))
                .andExpect(jsonPath("$.code").value("FORBIDDEN"));
        verify(launcher, org.mockito.Mockito.never()).read();

        when(authority.holdsActionAtom("READ_INSTANCE_CONTENT")).thenReturn(true);
        when(launcher.read()).thenReturn(view(4, BEFORE_SHA, "before"));
        mvc.perform(get(MANIFEST))
                .andExpect(status().isOk())
                .andExpect(header().string("ETag", "\"" + BEFORE_SHA + "\""))
                .andExpect(jsonPath("$.instanceId").value(INSTANCE.toString()))
                .andExpect(jsonPath("$.schemaVersion").value(1))
                .andExpect(jsonPath("$.revision").value(4))
                .andExpect(jsonPath("$.sha256").value(BEFORE_SHA))
                .andExpect(jsonPath("$.storageRoots[0].rootId").value("default"))
                .andExpect(jsonPath("$.dataRoot").value("G:/data/xihe"));
    }

    @Test
    void missingExpectationIsAConflictAndNeverWrites() throws Exception {
        when(authority.holdsActionAtom("WRITE_INSTANCE_CONTENT")).thenReturn(true);
        mvc.perform(patch(MANIFEST)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"description\":\"new description\"}"))
                .andExpect(status().isConflict())
                .andExpect(content().contentTypeCompatibleWith("application/problem+json"))
                .andExpect(jsonPath("$.code").value("INSTANCE_MANIFEST_CONFLICT"));
        verify(launcher, org.mockito.Mockito.never()).write(any());
    }

    @Test
    void staleRevisionIsAConflictWithStableProblemBody() throws Exception {
        when(authority.holdsActionAtom("WRITE_INSTANCE_CONTENT")).thenReturn(true);
        when(launcher.read("3")).thenThrow(new com.cc01cc.p.xihe.cp.config.CpApiException(
                HttpStatus.CONFLICT, "INSTANCE_MANIFEST_CONFLICT",
                "The instance manifest changed since the supplied revision/sha256"));

        mvc.perform(patch(MANIFEST)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"expectedRevision\":3,\"description\":\"new description\"}"))
                .andExpect(status().isConflict())
                .andExpect(content().contentTypeCompatibleWith("application/problem+json"))
                .andExpect(jsonPath("$.code").value("INSTANCE_MANIFEST_CONFLICT"))
                .andExpect(jsonPath("$.status").value(409))
                .andExpect(jsonPath("$.requestId").isNotEmpty());
        verify(launcher, org.mockito.Mockito.never()).write(any());
    }

    @Test
    void validWriteUsesTheExpectationAndRecordsHashesWithoutHostPath() throws Exception {
        when(authority.holdsActionAtom("WRITE_INSTANCE_CONTENT")).thenReturn(true);
        when(launcher.read("sha256:" + BEFORE_SHA)).thenReturn(view(4, BEFORE_SHA, "before"));
        when(launcher.write(any())).thenReturn(view(5, AFTER_SHA, "after"));

        mvc.perform(patch(MANIFEST)
                        .header("If-Match", "\"" + BEFORE_SHA + "\"")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"expectedRevision":4,"description":"after","purpose":"ops",
                                 "labels":{"team":"infra"}}
                                """))
                .andExpect(status().isOk())
                .andExpect(header().string("ETag", "\"" + AFTER_SHA + "\""))
                .andExpect(jsonPath("$.revision").value(5))
                .andExpect(jsonPath("$.sha256").value(AFTER_SHA));

        ArgumentCaptor<LauncherManifestCommand.WriteRequest> request =
                ArgumentCaptor.forClass(LauncherManifestCommand.WriteRequest.class);
        verify(launcher).write(request.capture());
        assertEquals("sha256:" + BEFORE_SHA, request.getValue().expected());
        assertEquals("after", request.getValue().description());
        assertEquals("ops", request.getValue().purpose());
        assertEquals(List.of("team=infra"), request.getValue().labelsAdd());
        assertTrue(request.getValue().storageRootAdds().isEmpty());

        ArgumentCaptor<String> detail = ArgumentCaptor.forClass(String.class);
        verify(audit).recordDurableChange(eq(ACTOR.toString()), isNull(),
                eq("instance_manifest_write"), eq("instance_manifest"),
                eq(INSTANCE.toString()), detail.capture());
        assertTrue(detail.getValue().contains("beforeSha256=" + BEFORE_SHA));
        assertTrue(detail.getValue().contains("afterSha256=" + AFTER_SHA));
        assertTrue(detail.getValue().contains("beforeRevision=4"));
        assertTrue(detail.getValue().contains("afterRevision=5"));
        assertFalse(detail.getValue().contains("C:\\"),
                "the audit detail must never carry a host path");
    }

    @Test
    void unknownTopLevelFieldIsInvalidRequest() throws Exception {
        when(authority.holdsActionAtom("WRITE_INSTANCE_CONTENT")).thenReturn(true);
        mvc.perform(patch(MANIFEST)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"expectedRevision\":4,\"instanceId\":\""
                                + UUID.randomUUID() + "\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith("application/problem+json"))
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"))
                .andExpect(jsonPath("$.detail").value(
                        org.hamcrest.Matchers.containsString("instanceId")));
        verify(launcher, org.mockito.Mockito.never()).read(anyString());
        verify(launcher, org.mockito.Mockito.never()).write(any());
    }

    @Test
    void writeWithoutWriteAtomIsForbidden() throws Exception {
        when(authority.holdsActionAtom("WRITE_INSTANCE_CONTENT")).thenReturn(false);
        mvc.perform(patch(MANIFEST)
                        .header("If-Match", "\"" + BEFORE_SHA + "\"")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"description\":\"x\"}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FORBIDDEN"));
        verify(launcher, org.mockito.Mockito.never()).read(anyString());
        verify(launcher, org.mockito.Mockito.never()).write(any());
    }

    @Test
    void launcherUnavailableIsServiceUnavailable() throws Exception {
        when(authority.holdsActionAtom("READ_INSTANCE_CONTENT")).thenReturn(true);
        when(launcher.read()).thenThrow(new com.cc01cc.p.xihe.cp.config.CpApiException(
                HttpStatus.SERVICE_UNAVAILABLE, "INSTANCE_MANIFEST_UNAVAILABLE",
                "XIHE_LAUNCHER_JAR and XIHE_INSTALL_DIR are not injected"));
        mvc.perform(get(MANIFEST))
                .andExpect(status().isServiceUnavailable())
                .andExpect(content().contentTypeCompatibleWith("application/problem+json"))
                .andExpect(jsonPath("$.code").value("INSTANCE_MANIFEST_UNAVAILABLE"));
    }

    @Test
    void realHttpRejectsAnonymousAndNonAdminThenAllowsInstanceAdmin() throws Exception {
        resetRealFixture();
        assertEquals(401, http("GET", MANIFEST, null, null, null).status());
        assertEquals(401, http("PATCH", MANIFEST, null, "{\"description\":\"x\"}", null).status());

        Identity user = register("nonadmin");
        assertEquals(403, http("GET", MANIFEST, user.token(), null, null).status());
        assertEquals(403, http("PATCH", MANIFEST, user.token(),
                "{\"description\":\"x\"}", null).status());

        Identity admin = admin("read-admin");
        HttpResult read = http("GET", MANIFEST, admin.token(), null, null);
        assertEquals(200, read.status(), read.body());
        JsonNode body = JSON.readTree(read.body());
        assertEquals(INSTANCE.toString(), body.path("instanceId").asText());
        assertEquals(1, body.path("schemaVersion").asInt());
        assertEquals("\"" + sha256(instanceRoot.resolve("instance.json")) + "\"", read.etag());
        String lower = read.body().toLowerCase(java.util.Locale.ROOT);
        assertFalse(lower.contains("secret"));
        assertFalse(lower.contains("runtime health"));
        assertFalse(lower.contains("actualport"));
    }

    @Test
    void realHttpLegalWriteRoundTripsAuditHashesAndBackup() throws Exception {
        resetRealFixture();
        Identity admin = admin("write-admin");
        HttpResult read = http("GET", MANIFEST, admin.token(), null, null);
        assertEquals(200, read.status(), read.body());
        JsonNode before = JSON.readTree(read.body());
        long revision = before.path("revision").asLong();
        String beforeSha = before.path("sha256").asText();
        byte[] beforeBytes = Files.readAllBytes(instanceRoot.resolve("instance.json"));
        String extraPath = portable(fixtureRun.resolve("extra-" + UUID.randomUUID()));

        Map<String, Object> patch = new LinkedHashMap<>();
        patch.put("expectedRevision", revision);
        patch.put("expectedSha256", beforeSha);
        patch.put("description", "after");
        patch.put("purpose", "test");
        patch.put("storageRoots", List.of(storageRoot("extra", extraPath)));
        patch.put("labels", Map.of("team", "infra"));
        patch.put("notes", List.of(Map.of("text", "first body")));
        HttpResult written = http("PATCH", MANIFEST + "?reason=acceptance", admin.token(),
                JSON.writeValueAsString(patch), "\"" + beforeSha + "\"");
        assertEquals(200, written.status(), written.body());
        JsonNode after = JSON.readTree(written.body());
        assertEquals(revision + 1, after.path("revision").asLong());
        assertEquals("\"" + after.path("sha256").asText() + "\"", written.etag());
        assertEquals("after", after.path("description").asText());
        assertEquals("test", after.path("purpose").asText());
        assertEquals("infra", after.path("labels").path("team").asText());
        assertEquals(2, after.path("storageRoots").size());
        assertEquals(extraPath, storageRootPath(after, "extra"));
        assertEquals("first body", after.path("notes").get(0).path("text").asText());
        assertEquals(sha256(instanceRoot.resolve("instance.json")), after.path("sha256").asText());
        assertTrue(Files.isRegularFile(instanceRoot.resolve("instance.json.bak")));
        org.junit.jupiter.api.Assertions.assertArrayEquals(
                beforeBytes, Files.readAllBytes(instanceRoot.resolve("instance.json.bak")));

        Map<String, Object> audit = realJdbc.queryForMap(
                "SELECT user_id, resource_type, resource_id, details FROM audit_logs"
                        + " WHERE action = ? ORDER BY created_at DESC LIMIT 1",
                "instance_manifest_write");
        assertEquals(admin.userId().toString(), String.valueOf(audit.get("user_id")));
        assertEquals("instance_manifest", audit.get("resource_type"));
        assertEquals(INSTANCE.toString(), audit.get("resource_id"));
        String details = String.valueOf(audit.get("details"));
        assertTrue(details.contains("beforeSha256=" + beforeSha));
        assertTrue(details.contains("afterSha256=" + after.path("sha256").asText()));
        assertTrue(details.contains("beforeRevision=" + revision));
        assertTrue(details.contains("afterRevision=" + (revision + 1)));
        assertTrue(details.contains("fields=description,purpose,storageRoots,labels,notes"));
        assertTrue(details.contains("reason=acceptance"));
        assertFalse(details.contains(fixtureRun.toString()));
        assertFalse(details.contains("C:\\"));
        assertFalse(details.contains("G:\\"));
    }

    @Test
    void realHttpStorageRootPathNoteBodyAndRootRemovalUseTheNarrowedContract() throws Exception {
        resetRealFixture();
        Identity admin = admin("edit-admin");
        JsonNode current = readManifest(admin);
        String firstPath = portable(fixtureRun.resolve("first-" + UUID.randomUUID()));
        Map<String, Object> add = new LinkedHashMap<>();
        add.put("expectedRevision", current.path("revision").asLong());
        add.put("expectedSha256", current.path("sha256").asText());
        add.put("storageRoots", List.of(storageRoot("extra", firstPath)));
        add.put("notes", List.of(Map.of("text", "first body")));
        HttpResult added = http("PATCH", MANIFEST, admin.token(), JSON.writeValueAsString(add), null);
        assertEquals(200, added.status(), added.body());
        JsonNode withNote = JSON.readTree(added.body());
        JsonNode note = withNote.path("notes").get(0);

        String secondPath = portable(fixtureRun.resolve("second-" + UUID.randomUUID()));
        Map<String, Object> edit = new LinkedHashMap<>();
        edit.put("expectedRevision", withNote.path("revision").asLong());
        edit.put("expectedSha256", withNote.path("sha256").asText());
        edit.put("storageRoots", List.of(storageRoot("extra", secondPath)));
        edit.put("notes", List.of(Map.of("id", note.path("id").asText(), "text", "edited body")));
        HttpResult edited = http("PATCH", MANIFEST, admin.token(), JSON.writeValueAsString(edit), null);
        assertEquals(200, edited.status(), edited.body());
        JsonNode afterEdit = JSON.readTree(edited.body());
        assertEquals(secondPath, storageRootPath(afterEdit, "extra"));
        assertEquals("edited body", afterEdit.path("notes").get(0).path("text").asText());
        assertEquals(note.path("author").asText(), afterEdit.path("notes").get(0).path("author").asText());
        assertEquals(note.path("createdAt").asText(), afterEdit.path("notes").get(0).path("createdAt").asText());

        Map<String, Object> remove = new LinkedHashMap<>();
        remove.put("expectedRevision", afterEdit.path("revision").asLong());
        remove.put("expectedSha256", afterEdit.path("sha256").asText());
        remove.put("removeStorageRootIds", List.of("extra"));
        HttpResult removed = http("PATCH", MANIFEST, admin.token(), JSON.writeValueAsString(remove), null);
        assertEquals(200, removed.status(), removed.body());
        JsonNode afterRemove = JSON.readTree(removed.body());
        assertEquals(1, afterRemove.path("storageRoots").size());
        assertEquals("default", afterRemove.path("storageRoots").get(0).path("rootId").asText());
        assertEquals("edited body", afterRemove.path("notes").get(0).path("text").asText());
    }

    @Test
    void realHttpMissingAndStaleExpectationsConflictWithoutWriting() throws Exception {
        resetRealFixture();
        Identity admin = admin("conflict-admin");
        JsonNode current = readManifest(admin);
        byte[] bytes = Files.readAllBytes(instanceRoot.resolve("instance.json"));

        HttpResult missing = http("PATCH", MANIFEST, admin.token(),
                "{\"description\":\"missing expectation\"}", null);
        assertEquals(409, missing.status(), missing.body());
        assertEquals("INSTANCE_MANIFEST_CONFLICT", JSON.readTree(missing.body()).path("code").asText());
        org.junit.jupiter.api.Assertions.assertArrayEquals(
                bytes, Files.readAllBytes(instanceRoot.resolve("instance.json")));

        Map<String, Object> stale = new LinkedHashMap<>();
        stale.put("expectedRevision", current.path("revision").asLong() + 1);
        stale.put("description", "stale revision");
        HttpResult staleRevision = http("PATCH", MANIFEST, admin.token(),
                JSON.writeValueAsString(stale), null);
        assertEquals(409, staleRevision.status(), staleRevision.body());
        org.junit.jupiter.api.Assertions.assertArrayEquals(
                bytes, Files.readAllBytes(instanceRoot.resolve("instance.json")));

        HttpResult staleSha = http("PATCH", MANIFEST, admin.token(),
                "{\"description\":\"stale sha\"}", "\"" + "0".repeat(64) + "\"");
        assertEquals(409, staleSha.status(), staleSha.body());
        org.junit.jupiter.api.Assertions.assertArrayEquals(
                bytes, Files.readAllBytes(instanceRoot.resolve("instance.json")));
        assertFalse(Files.exists(instanceRoot.resolve("instance.json.bak")));
    }

    @Test
    void realHttpUnknownTopLevelFieldIsInvalidRequest() throws Exception {
        resetRealFixture();
        Identity admin = admin("unknown-admin");
        JsonNode current = readManifest(admin);
        byte[] bytes = Files.readAllBytes(instanceRoot.resolve("instance.json"));
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("expectedRevision", current.path("revision").asLong());
        body.put("instanceId", UUID.randomUUID().toString());
        HttpResult response = http("PATCH", MANIFEST, admin.token(),
                JSON.writeValueAsString(body), null);
        assertEquals(400, response.status(), response.body());
        assertEquals("INVALID_REQUEST", JSON.readTree(response.body()).path("code").asText());
        org.junit.jupiter.api.Assertions.assertArrayEquals(
                bytes, Files.readAllBytes(instanceRoot.resolve("instance.json")));
    }

    @Test
    void realHttpOverlappingAndJunctionRootsAreRejectedWithoutWriting() throws Exception {
        resetRealFixture();
        Identity admin = admin("root-admin");
        JsonNode current = readManifest(admin);
        byte[] bytes = Files.readAllBytes(instanceRoot.resolve("instance.json"));

        String overlapPath = portable(instanceRoot.resolve("data").resolve("blobs").resolve("nested"));
        HttpResult overlap = patchRoot(admin, current, "nested", overlapPath);
        assertEquals(400, overlap.status(), overlap.body());
        assertEquals("INVALID_REQUEST", JSON.readTree(overlap.body()).path("code").asText());
        org.junit.jupiter.api.Assertions.assertArrayEquals(
                bytes, Files.readAllBytes(instanceRoot.resolve("instance.json")));

        Path junction = fixtureRun.resolve("junction-install");
        createJunction(junction, installDir);
        try {
            HttpResult escape = patchRoot(admin, current, "escape", portable(junction));
            assertEquals(400, escape.status(), escape.body());
            org.junit.jupiter.api.Assertions.assertArrayEquals(
                    bytes, Files.readAllBytes(instanceRoot.resolve("instance.json")));
        } finally {
            removeJunction(junction);
        }
        assertFalse(Files.exists(instanceRoot.resolve("instance.json.bak")));
    }

    @Test
    void realHttpMissingLauncherJarIsServiceUnavailable() throws Exception {
        resetRealFixture();
        Identity admin = admin("unavailable-admin");
        assertEquals(200, http("GET", MANIFEST, admin.token(), null, null).status());
        Path hidden = launcherJar.resolveSibling("xihe-launcher.jar.hidden");
        Files.move(launcherJar, hidden, StandardCopyOption.REPLACE_EXISTING);
        try {
            HttpResult response = http("GET", MANIFEST, admin.token(), null, null);
            assertEquals(503, response.status(), response.body());
            assertEquals("INSTANCE_MANIFEST_UNAVAILABLE",
                    JSON.readTree(response.body()).path("code").asText());
        } finally {
            Files.move(hidden, launcherJar, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    @Test
    void realHttpConcurrentWritesKeepOneWinnerOneConflictAndOneValidManifest() throws Exception {
        resetRealFixture();
        Identity admin = admin("cas-admin");
        JsonNode current = readManifest(admin);
        long revision = current.path("revision").asLong();
        String sha = current.path("sha256").asText();
        byte[] before = Files.readAllBytes(instanceRoot.resolve("instance.json"));

        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch go = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<HttpResult> first = pool.submit(() -> {
                ready.countDown();
                go.await(10, TimeUnit.SECONDS);
                return concurrentPatch(admin, revision, sha, "first");
            });
            Future<HttpResult> second = pool.submit(() -> {
                ready.countDown();
                go.await(10, TimeUnit.SECONDS);
                return concurrentPatch(admin, revision, sha, "second");
            });
            assertTrue(ready.await(10, TimeUnit.SECONDS));
            go.countDown();
            List<Integer> statuses = new ArrayList<>(List.of(
                    first.get(60, TimeUnit.SECONDS).status(),
                    second.get(60, TimeUnit.SECONDS).status()));
            statuses.sort(Comparator.naturalOrder());
            assertEquals(List.of(200, 409), statuses);
        } finally {
            pool.shutdownNow();
        }

        JsonNode finalView = readManifest(admin);
        assertEquals(revision + 1, finalView.path("revision").asLong());
        String writer = finalView.path("labels").path("writer").asText();
        assertTrue("first".equals(writer) || "second".equals(writer));
        assertEquals(1, finalView.path("labels").size());
        assertEquals(sha256(instanceRoot.resolve("instance.json")), finalView.path("sha256").asText());
        org.junit.jupiter.api.Assertions.assertArrayEquals(
                before, Files.readAllBytes(instanceRoot.resolve("instance.json.bak")));
    }

    @AfterAll
    static void stopRealStack() {
        if (realApp != null) {
            realApp.close();
            realApp = null;
        }
    }

    private static void resetRealFixture() throws Exception {
        ensureRealStack();
        Files.createDirectories(instanceRoot.resolve("data").resolve("blobs"));
        Files.createDirectories(runtimeCacheRoot);
        Files.deleteIfExists(instanceRoot.resolve("instance.json.bak"));
        writeInitialManifest();
        for (String suffix : List.of("", "-wal", "-shm", ".init.lock")) {
            Files.deleteIfExists(Path.of(managerDb + suffix));
        }
        realJdbc.update("DELETE FROM audit_logs WHERE action = ?", "instance_manifest_write");
    }

    private static synchronized void ensureRealStack() throws Exception {
        if (realApp != null) {
            return;
        }
        Assumptions.assumeTrue(DockerClientFactory.instance().isDockerAvailable(),
                "Docker/Testcontainers is unavailable; task-2031 real HTTP+PG acceptance skipped");
        String configured = System.getProperty("xihe.lane.fixture");
        Path fixtureRoot = configured == null || configured.isBlank()
                ? Path.of(System.getProperty("java.io.tmpdir"), "xihe-task2031-" + ProcessHandle.current().pid())
                : Path.of(configured);
        fixtureRun = fixtureRoot.resolve("run-" + UUID.randomUUID());
        installDir = fixtureRun.resolve("install");
        instanceRoot = fixtureRun.resolve("instance");
        managerDb = fixtureRun.resolve("manager").resolve("manager.db");
        runtimeCacheRoot = fixtureRun.resolve("runtimes");
        launcherJar = installDir.resolve("app").resolve("xihe-launcher.jar");
        Files.createDirectories(launcherJar.getParent());
        Files.createDirectories(instanceRoot.resolve("data").resolve("blobs"));
        Files.createDirectories(runtimeCacheRoot);
        buildLauncherJar(fixtureRun.resolve("launcher-classes"));
        writeInitialManifest();

        TestDatabaseProvider.DatabaseRef database =
                TestDatabaseProvider.migratedDatabase("instanceManifest2031");
        List<String> arguments = new ArrayList<>(List.of(
                "--spring.profiles.active=test",
                "--server.port=0",
                "--spring.datasource.url=" + database.jdbcUrl(),
                "--spring.datasource.username=" + database.username(),
                "--spring.datasource.password=" + database.password(),
                "--spring.datasource.driver-class-name=" + TestDatabaseProvider.driverClassName(),
                "--xihe.launcher.jar=" + launcherJar,
                "--xihe.install.dir=" + installDir,
                "--xihe.data.dir=" + instanceRoot,
                "--xihe.manager.db=" + managerDb,
                "--xihe.runtime.cache.root=" + runtimeCacheRoot,
                "--spring.main.banner-mode=off",
                "--logging.level.root=WARN"));
        realApp = new SpringApplication(CpApplication.class).run(arguments.toArray(String[]::new));
        String port = realApp.getEnvironment().getProperty("local.server.port");
        realBaseUrl = "http://127.0.0.1:" + port;
        realJdbc = realApp.getBean(JdbcTemplate.class);
        realAuthz = realApp.getBean(AuthzContext.class);
    }

    private static void buildLauncherJar(Path classes) throws Exception {
        Path source = Path.of("..", "pkg", "launcher", "src", "com", "cc01cc", "xihe", "pkg")
                .toAbsolutePath().normalize();
        List<String> sources = new ArrayList<>();
        for (String name : List.of("Launcher.java", "RuntimeCache.java", "InstanceJson.java",
                "InstanceSchema.java", "ManagerState.java", "BackupArchive.java")) {
            Path file = source.resolve(name);
            assertTrue(Files.isRegularFile(file), "launcher source missing: " + file);
            sources.add(file.toString());
        }
        Files.createDirectories(classes);
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        assertTrue(compiler != null, "the test lane requires a JDK with javac");
        ByteArrayOutputStream diagnostics = new ByteArrayOutputStream();
        List<String> arguments = new ArrayList<>(List.of("-encoding", "UTF-8", "-d", classes.toString()));
        arguments.addAll(sources);
        int result = compiler.run(null, null, diagnostics, arguments.toArray(String[]::new));
        assertEquals(0, result, diagnostics.toString(StandardCharsets.UTF_8));

        Manifest manifest = new Manifest();
        manifest.getMainAttributes().put(java.util.jar.Attributes.Name.MANIFEST_VERSION, "1.0");
        manifest.getMainAttributes().put(java.util.jar.Attributes.Name.MAIN_CLASS,
                "com.cc01cc.xihe.pkg.Launcher");
        try (OutputStream output = Files.newOutputStream(launcherJar);
                JarOutputStream jar = new JarOutputStream(output, manifest);
                var files = Files.walk(classes)) {
            for (Path file : files.filter(Files::isRegularFile).toList()) {
                String name = classes.relativize(file).toString().replace('\\', '/');
                jar.putNextEntry(new JarEntry(name));
                Files.copy(file, jar);
                jar.closeEntry();
            }
        }
    }

    private static void writeInitialManifest() throws Exception {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("schemaVersion", 1);
        root.put("instanceId", INSTANCE.toString());
        root.put("purpose", "candidate");
        root.put("description", "seed");
        root.put("dataRoot", portable(instanceRoot));
        root.put("versions", new LinkedHashMap<>(Map.of(
                "app", "1.0.0", "pg", "17", "node", "24", "mxc", "1.0")));
        root.put("ports", new LinkedHashMap<>(Map.of(
                "ui", 21_800, "cp", 21_801, "agent", 21_802, "runtime", 21_803, "pg", 21_804)));
        Map<String, Object> defaultRoot = new LinkedHashMap<>();
        defaultRoot.put("rootId", "default");
        defaultRoot.put("kind", "local");
        defaultRoot.put("path", portable(instanceRoot.resolve("data").resolve("blobs")));
        defaultRoot.put("quotaBytes", 1_000_000_000L);
        defaultRoot.put("priority", 0);
        defaultRoot.put("enabled", true);
        root.put("storageRoots", List.of(defaultRoot));
        root.put("labels", new LinkedHashMap<>());
        root.put("notes", new ArrayList<>());
        Files.writeString(instanceRoot.resolve("instance.json"),
                JSON.writeValueAsString(root) + "\n", StandardCharsets.UTF_8);
    }

    private static JsonNode readManifest(Identity admin) throws Exception {
        HttpResult read = http("GET", MANIFEST, admin.token(), null, null);
        assertEquals(200, read.status(), read.body());
        return JSON.readTree(read.body());
    }

    private static HttpResult concurrentPatch(
            Identity admin, long revision, String sha, String writer) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("expectedRevision", revision);
        body.put("expectedSha256", sha);
        body.put("labels", Map.of("writer", writer));
        return http("PATCH", MANIFEST, admin.token(), JSON.writeValueAsString(body), null);
    }

    private static HttpResult patchRoot(
            Identity admin, JsonNode current, String rootId, String path) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("expectedRevision", current.path("revision").asLong());
        body.put("expectedSha256", current.path("sha256").asText());
        body.put("storageRoots", List.of(storageRoot(rootId, path)));
        return http("PATCH", MANIFEST, admin.token(), JSON.writeValueAsString(body), null);
    }

    private static Map<String, Object> storageRoot(String rootId, String path) {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("rootId", rootId);
        root.put("kind", "local");
        root.put("path", path);
        root.put("quotaBytes", 1_000_000);
        root.put("priority", 0);
        root.put("enabled", true);
        return root;
    }

    private static String storageRootPath(JsonNode view, String rootId) {
        for (JsonNode root : view.path("storageRoots")) {
            if (rootId.equals(root.path("rootId").asText())) {
                return root.path("path").asText();
            }
        }
        return null;
    }

    private static Identity register(String prefix) throws Exception {
        String email = prefix + "-" + UUID.randomUUID() + "@test.com";
        HttpResult response = http("POST", "/api/v1/auth/register", null,
                JSON.writeValueAsString(Map.of(
                        "email", email,
                        "password", TestDataFactory.PASSWORD,
                        "name", "task-2031")), null);
        assertEquals(201, response.status(), response.body());
        JsonNode body = JSON.readTree(response.body());
        return new Identity(body.path("accessToken").asText(),
                UUID.fromString(body.path("user").path("id").asText()));
    }

    private static Identity admin(String prefix) throws Exception {
        Identity identity = register(prefix);
        String permissions = "[{\"actionClass\":\"READ_INSTANCE_CONTENT\",\"resource\":\"*\"},"
                + "{\"actionClass\":\"WRITE_INSTANCE_CONTENT\",\"resource\":\"*\"}]";
        realJdbc.update("INSERT INTO grants (id, subject_type, subject_id, permissions, source,"
                        + " template_name, scope_type) VALUES (gen_random_uuid(), 'user', CAST(? AS UUID),"
                        + " CAST(? AS JSONB), 'template', 'task-2031-fixture', 'instance')",
                identity.userId(), permissions);
        realAuthz.invalidateAll();
        return identity;
    }

    private static HttpResult http(
            String method, String path, String token, String body, String ifMatch) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(realBaseUrl + path))
                .timeout(Duration.ofSeconds(60));
        if (token != null) {
            builder.header("Authorization", "Bearer " + token);
        }
        if (ifMatch != null) {
            builder.header("If-Match", ifMatch);
        }
        if (body != null) {
            builder.header("Content-Type", "application/json");
        }
        if ("GET".equals(method)) {
            builder.GET();
        } else {
            builder.method(method, HttpRequest.BodyPublishers.ofString(body == null ? "" : body));
        }
        HttpResponse<String> response = HTTP.send(builder.build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        return new HttpResult(response.statusCode(), response.body(),
                response.headers().firstValue("ETag").orElse(null));
    }

    private static String sha256(Path file) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        return HexFormat.of().formatHex(digest.digest(Files.readAllBytes(file)));
    }

    private static String portable(Path path) {
        return path.toAbsolutePath().normalize().toString().replace('\\', '/');
    }

    private static void createJunction(Path link, Path target) throws Exception {
        Process process = new ProcessBuilder("cmd.exe", "/c", "mklink", "/J",
                link.toString(), target.toString()).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertEquals(0, process.waitFor(), output);
    }

    private static void removeJunction(Path link) throws Exception {
        if (Files.exists(link)) {
            Process process = new ProcessBuilder("cmd.exe", "/c", "rmdir", link.toString())
                    .redirectErrorStream(true).start();
            process.waitFor();
        }
    }

    private record Identity(String token, UUID userId) {
    }

    private record HttpResult(int status, String body, String etag) {
    }

    private static InstanceManifestWire.View view(long revision, String sha, String description) {
        return new InstanceManifestWire.View(
                1, INSTANCE, "ops", description, "G:/data/xihe",
                new InstanceManifestWire.Versions("1.0.0", "17", "24", "1.0"),
                new InstanceManifestWire.Ports(3000, 8080, 8081, 8082, 5432),
                List.of(new InstanceManifestWire.StorageRoot(
                        "default", "primary", "G:/data/xihe/blobs", 0, 0, true)),
                Map.of("team", "infra"),
                List.of(new InstanceManifestWire.Note(
                        "note-1", null, "hello", "admin", "2026-12-07T00:00:00Z")),
                revision, sha, "2026-12-06T00:00:00Z", "2026-12-07T00:00:00Z");
    }
}
