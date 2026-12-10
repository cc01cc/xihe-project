package com.cc01cc.p.xihe.cp.crossmodule;

import com.cc01cc.p.xihe.cp.support.TestRestClient;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceRoot;
import com.cc01cc.p.xihe.cp.chat.repository.ChatRunRepository;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceRootRepository;
import tools.jackson.databind.JsonNode;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.io.IOException;
import java.nio.file.Files;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * PLAN-0639 M1 root CRUD: the gaps left by the M7/M8 closeout audit (task-14) — add / patch /
 * delete plus the two documented conflict codes.
 *
 * <p>Uses the WireMock lane because creating a {@code direct_attach} workspace needs a reachable
 * Runtime capability probe; the probe is stubbed READY below. Everything after creation
 * ({@code POST/PATCH/DELETE /api/v1/workspaces/{id}/roots…}) is pure CP.</p>
 */
class WorkspaceRootCrudTest extends AbstractWireMockTest {

    @org.springframework.test.context.DynamicPropertySource
    static void runtimeUrl(org.springframework.test.context.DynamicPropertyRegistry registry) {
        registry.add("cp.mcp.runtime-url", () -> "http://localhost:" + wireMock.port());
    }

    @Autowired
    private WorkspaceRootRepository workspaceRootRepository;

    @Autowired
    private ChatRunRepository chatRunRepository;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private com.cc01cc.p.xihe.cp.workspace.service.WorkspaceExecutionSpecService executionSpecService;

    private String token;

    @BeforeEach
    void setUpRootCrud() {
        token = registerAndLogin();
        wireMock.stubFor(post(urlEqualTo("/internal/v1/runtime/capabilities/direct-attach/probe"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("{\"contractVersion\":\"v1\",\"backendKind\":\"windows-host\","
                                + "\"backendRevision\":\"builtin\",\"maturity\":\"stable\","
                                + "\"executionMode\":\"windows-host\",\"available\":true}")));
    }

    private String tempPath(String suffix) {
        try {
            return Files.createTempDirectory("root-crud-" + suffix).toAbsolutePath().toString();
        } catch (IOException cause) {
            throw new IllegalStateException("cannot create the fixture host directory", cause);
        }
    }

    private ResponseEntity<String> createWorkspace(List<String> rootPaths) {
        List<Map<String, String>> roots = new java.util.ArrayList<>();
        for (String path : rootPaths) {
            roots.add(Map.of("path", path));
        }
        Map<String, Object> body = new java.util.LinkedHashMap<>();
        body.put("name", "root-crud-" + UUID.randomUUID());
        body.put("storageMode", "direct_attach");
        body.put("executionMode", "windows-host");
        body.put("acknowledgeNoIsolation", true);
        body.put("roots", roots);
        if (rootPaths.size() > 1) {
            // task-2088: a multi-root workspace must name its default root explicitly.
            body.put("defaultRootPath", rootPaths.get(0));
        }
        return restClient.exchange(url("/api/v1/workspaces"), HttpMethod.POST,
                entityWithAuth(body, token), String.class);
    }

    private ResponseEntity<String> createWorkspaceWithKey(List<String> rootPaths, String idempotencyKey,
            String name) {
        List<Map<String, String>> roots = new java.util.ArrayList<>();
        for (String path : rootPaths) {
            roots.add(Map.of("path", path));
        }
        Map<String, Object> body = new java.util.LinkedHashMap<>();
        body.put("name", name);
        body.put("storageMode", "direct_attach");
        body.put("executionMode", "windows-host");
        body.put("acknowledgeNoIsolation", true);
        body.put("roots", roots);
        if (rootPaths.size() > 1) {
            body.put("defaultRootPath", rootPaths.get(0));
        }
        org.springframework.http.HttpHeaders headers = new org.springframework.http.HttpHeaders();
        headers.setContentType(org.springframework.http.MediaType.APPLICATION_JSON);
        headers.setBearerAuth(token);
        headers.set("Idempotency-Key", idempotencyKey);
        return restClient.exchange(url("/api/v1/workspaces"), HttpMethod.POST,
                new org.springframework.http.HttpEntity<>(body, headers), String.class);
    }

    private String createWorkspaceOrFail(String rootPath) {
        ResponseEntity<String> created = createWorkspace(List.of(rootPath));
        assertEquals(HttpStatus.CREATED, created.getStatusCode(), String.valueOf(created.getBody()));
        return idOf(created.getBody());
    }

    private static String idOf(String json) {
        try {
            return objectMapperStatic().readTree(json).path("id").asText();
        } catch (tools.jackson.core.JacksonException cause) {
            throw new IllegalStateException("invalid JSON: " + json, cause);
        }
    }

    private static tools.jackson.databind.ObjectMapper objectMapperStatic() {
        return new tools.jackson.databind.ObjectMapper();
    }

    private JsonNode getWorkspace(String workspaceId) throws IOException {
        ResponseEntity<String> view = restClient.exchange(
                url("/api/v1/workspaces/" + workspaceId), HttpMethod.GET,
                new HttpEntity<>(authHeaders()), String.class);
        assertEquals(HttpStatus.OK, view.getStatusCode(), String.valueOf(view.getBody()));
        return objectMapper.readTree(view.getBody());
    }

    private HttpHeaders authHeaders() {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setBearerAuth(token);
        return headers;
    }

    /**
     * PATCH is not supported by the default {@code SimpleClientHttpRequestFactory}; the JDK client
     * factory speaks it. Same non-error handling for 4xx as the base {@link TestRestClient} so the
     * conflict assertions can read the problem body instead of catching an exception.
     */
    private com.cc01cc.p.xihe.cp.support.TestRestClient patchTemplate() {
        com.cc01cc.p.xihe.cp.support.TestRestClient client = new com.cc01cc.p.xihe.cp.support.TestRestClient(
                new org.springframework.http.client.JdkClientHttpRequestFactory());
        client.setErrorHandler(new org.springframework.web.client.DefaultResponseErrorHandler() {
            @Override
            public boolean hasError(org.springframework.http.HttpStatusCode statusCode) {
                return statusCode.is5xxServerError();
            }
        });
        return client;
    }

    private static String problemCode(String body) {
        try {
            return objectMapperStatic().readTree(body).path("code").asText();
        } catch (tools.jackson.core.JacksonException cause) {
            throw new IllegalStateException("invalid problem JSON: " + body, cause);
        }
    }

    // ── create ───────────────────────────────────────────────────────────────

    @Test
    void createProjectsPrimaryRootInvariant() throws IOException {
        String path = tempPath("primary");
        String workspaceId = createWorkspaceOrFail(path);

        JsonNode roots = getWorkspace(workspaceId).path("roots");
        assertEquals(1, roots.size());
        String primaryRootId = roots.get(0).path("id").asText();
        assertNotEquals(workspaceId, primaryRootId,
                "V286: the root row has its own id; workspace id is not the root id");
        assertEquals(0, roots.get(0).path("position").asInt());

        // The projection deliberately exposes only id/alias/position; the canonical host path
        // lives on the row (design §2: lowercase canonical, one row per declared root).
        WorkspaceRoot row = workspaceRootRepository.findById(UUID.fromString(primaryRootId)).orElseThrow();
        assertEquals(lexical(path), row.getHostPath());
        assertEquals(0, row.getPosition());
    }

    @Test
    void createRejectsPartiallyOverlappingRoots() {
        String base = tempPath("overlap");
        try {
            Files.createDirectories(java.nio.file.Path.of(base + "-2"));
        } catch (IOException cause) {
            throw new IllegalStateException(cause);
        }
        ResponseEntity<String> created = createWorkspace(List.of(base, base + "-2"));

        assertEquals(HttpStatus.BAD_REQUEST, created.getStatusCode());
        assertEquals("INVALID_ROOT_OVERLAP", problemCode(created.getBody()));
    }

    @Test
    void createAllowsNestedRoots() throws IOException {
        String parent = tempPath("parent");
        Files.createDirectories(java.nio.file.Path.of(parent, "nested"));
        // D39-5b: a fully-contained nested root is allowed (own shadow repo, deepest-root
        // attribution); only partial overlap is refused. Windows roots keep `\`, so the
        // component-boundary check must normalise separators before comparing.
        ResponseEntity<String> created = createWorkspace(List.of(parent, parent + "\\nested"));
        assertEquals(HttpStatus.CREATED, created.getStatusCode(), String.valueOf(created.getBody()));

        JsonNode roots = getWorkspace(idOf(created.getBody())).path("roots");
        assertEquals(2, roots.size());
    }

    // ── add ─────────────────────────────────────────────────────────────────

    @Test
    void addRootCreatesSecondRootAtNextPosition() throws IOException {
        String primary = tempPath("primary-add");
        String workspaceId = createWorkspaceOrFail(primary);
        String second = tempPath("second");
        String primaryRootId = getWorkspace(workspaceId).path("roots").get(0).path("id").asText();

        ResponseEntity<String> added = restClient.exchange(
                url("/api/v1/workspaces/" + workspaceId + "/roots"), HttpMethod.POST,
                entityWithAuth(Map.of("path", second, "alias", "beta"), token), String.class);
        assertEquals(HttpStatus.CREATED, added.getStatusCode(), String.valueOf(added.getBody()));

        JsonNode addedRoot = objectMapper.readTree(added.getBody());
        assertNotEquals(workspaceId, addedRoot.path("id").asText(), "a declared root is not the primary root");
        assertEquals(1, addedRoot.path("position").asInt());
        assertEquals("beta", addedRoot.path("alias").asText());

        JsonNode roots = getWorkspace(workspaceId).path("roots");
        assertEquals(2, roots.size());
        assertEquals(List.of(0, 1),
                List.of(roots.get(0).path("position").asInt(), roots.get(1).path("position").asInt()));
        assertEquals(primaryRootId, roots.get(0).path("id").asText(), "position 0 stays the primary root");
    }

    @Test
    void addRootRejectsDuplicatePathConflict() {
        String primary = tempPath("primary-dup");
        String workspaceId = createWorkspaceOrFail(primary);

        ResponseEntity<String> duplicate = restClient.exchange(
                url("/api/v1/workspaces/" + workspaceId + "/roots"), HttpMethod.POST,
                entityWithAuth(Map.of("path", primary), token), String.class);

        assertEquals(HttpStatus.CONFLICT, duplicate.getStatusCode(), String.valueOf(duplicate.getBody()));
        assertEquals("ROOT_PATH_CONFLICT", problemCode(duplicate.getBody()));
    }

    // ── task-517: separator spelling must not buy a second root / a second workspace ───────

    private static String otherSeparator(String path) {
        return path.indexOf('\\') >= 0 ? path.replace('\\', '/') : path.replace('/', '\\');
    }

    /** task-517: storage now holds the lexical canonical form (\ -> /, lowercase). */
    private static String lexical(String path) {
        return path.replace('\\', '/').toLowerCase(java.util.Locale.ROOT);
    }

    @Test
    void createRejectsDuplicateRootsAcrossSeparators() {
        String primary = tempPath("create-dup-sep");
        ResponseEntity<String> created = createWorkspace(List.of(primary, otherSeparator(primary)));
        assertEquals(HttpStatus.BAD_REQUEST, created.getStatusCode(), String.valueOf(created.getBody()));
    }

    @Test
    void addRootRejectsDuplicateAcrossSeparators() {
        String primary = tempPath("primary-dup-sep");
        String workspaceId = createWorkspaceOrFail(primary);
        ResponseEntity<String> duplicate = restClient.exchange(
                url("/api/v1/workspaces/" + workspaceId + "/roots"), HttpMethod.POST,
                entityWithAuth(Map.of("path", otherSeparator(primary)), token), String.class);
        assertEquals(HttpStatus.CONFLICT, duplicate.getStatusCode(), String.valueOf(duplicate.getBody()));
        assertEquals("ROOT_PATH_CONFLICT", problemCode(duplicate.getBody()));
    }

    @Test
    void idempotencyKeyReuseAcrossSeparatorsReturnsExistingWorkspace() {
        String primary = tempPath("idem-sep");
        String key = UUID.randomUUID().toString();
        String name = "root-crud-" + UUID.randomUUID();
        ResponseEntity<String> first = createWorkspaceWithKey(List.of(primary), key, name);
        assertEquals(HttpStatus.CREATED, first.getStatusCode(), String.valueOf(first.getBody()));
        ResponseEntity<String> second = createWorkspaceWithKey(List.of(otherSeparator(primary)), key, name);
        assertEquals(first.getStatusCode().is2xxSuccessful(), second.getStatusCode().is2xxSuccessful(),
                String.valueOf(second.getBody()));
        assertEquals(idOf(first.getBody()), idOf(second.getBody()), String.valueOf(second.getBody()));
    }

    @Test
    void addRootRejectsPartialOverlapWithPrimaryRoot() {
        String primary = tempPath("primary-overlap");
        String workspaceId = createWorkspaceOrFail(primary);
        try {
            Files.createDirectories(java.nio.file.Path.of(primary + "-2"));
        } catch (IOException cause) {
            throw new IllegalStateException(cause);
        }

        // `…-primary-overlap-2` shares a textual prefix with the primary root but is neither
        // equal nor nested — creation would answer 400 and POST /roots must agree.
        ResponseEntity<String> overlapping = restClient.exchange(
                url("/api/v1/workspaces/" + workspaceId + "/roots"), HttpMethod.POST,
                entityWithAuth(Map.of("path", primary + "-2"), token), String.class);

        assertEquals(HttpStatus.BAD_REQUEST, overlapping.getStatusCode(),
                String.valueOf(overlapping.getBody()));
        assertEquals("INVALID_ROOT_OVERLAP", problemCode(overlapping.getBody()));
    }

    @Test
    void addRootAllowsFullyNestedRoot() throws IOException {
        String primary = tempPath("primary-nested");
        String workspaceId = createWorkspaceOrFail(primary);
        Files.createDirectories(java.nio.file.Path.of(primary, "nested"));

        // D39-5b: fully nested is allowed (own shadow repo, deepest-root attribution).
        ResponseEntity<String> nested = restClient.exchange(
                url("/api/v1/workspaces/" + workspaceId + "/roots"), HttpMethod.POST,
                entityWithAuth(Map.of("path", primary + "\\nested"), token), String.class);

        assertEquals(HttpStatus.CREATED, nested.getStatusCode(), String.valueOf(nested.getBody()));
        assertEquals(2, getWorkspace(workspaceId).path("roots").size());
    }

    @Test
    void patchRootUpdatesAliasAndReordersPositions() throws IOException {
        String primary = tempPath("primary-patch");
        String workspaceId = createWorkspaceOrFail(primary);
        String second = tempPath("patch-second");
        ResponseEntity<String> added = restClient.exchange(
                url("/api/v1/workspaces/" + workspaceId + "/roots"), HttpMethod.POST,
                entityWithAuth(Map.of("path", second, "alias", "beta"), token), String.class);
        String rootId = objectMapper.readTree(added.getBody()).path("id").asText();

        ResponseEntity<String> patched = patchTemplate().exchange(
                url("/api/v1/workspaces/" + workspaceId + "/roots/" + rootId), HttpMethod.PATCH,
                entityWithAuth(Map.of("alias", "renamed", "position", 0), token), String.class);
        assertEquals(HttpStatus.OK, patched.getStatusCode(), String.valueOf(patched.getBody()));

        String primaryRootId = workspaceRootRepository
                .findByWorkspaceIdAndDeletedAtIsNullOrderByPositionAsc(UUID.fromString(workspaceId)).stream()
                .filter(root -> root.getPosition() == 1)
                .findFirst().orElseThrow().getId().toString();
        JsonNode roots = getWorkspace(workspaceId).path("roots");
        assertEquals("renamed", roots.get(0).path("alias").asText());
        assertEquals(rootId, roots.get(0).path("id").asText(), "position 0 now belongs to the patched root");
        assertEquals(primaryRootId, roots.get(1).path("id").asText(),
                "the primary root shifted to position 1");
    }

    // ── delete ──────────────────────────────────────────────────────────────

    @Test
    void deleteRootSoftDeletesAndHidesItFromTheProjection() throws IOException {
        String primary = tempPath("primary-del");
        String workspaceId = createWorkspaceOrFail(primary);
        String second = tempPath("delete-second");
        ResponseEntity<String> added = restClient.exchange(
                url("/api/v1/workspaces/" + workspaceId + "/roots"), HttpMethod.POST,
                entityWithAuth(Map.of("path", second), token), String.class);
        String rootId = objectMapper.readTree(added.getBody()).path("id").asText();

        ResponseEntity<String> deleted = restClient.exchange(
                url("/api/v1/workspaces/" + workspaceId + "/roots/" + rootId), HttpMethod.DELETE,
                new HttpEntity<>(authHeaders()), String.class);
        assertEquals(HttpStatus.NO_CONTENT, deleted.getStatusCode(), String.valueOf(deleted.getBody()));

        JsonNode roots = getWorkspace(workspaceId).path("roots");
        assertEquals(1, roots.size(), "a soft-deleted root disappears from the projection");
        WorkspaceRoot row = workspaceRootRepository.findById(UUID.fromString(rootId)).orElseThrow();
        assertNotNull(row.getDeletedAt(), "the row is soft-deleted, never physically removed (slice attribution)");
    }

    @Test
    void deleteUnknownRootIsNotFound() {
        String workspaceId = createWorkspaceOrFail(tempPath("primary-404"));

        ResponseEntity<String> missing = restClient.exchange(
                url("/api/v1/workspaces/" + workspaceId + "/roots/" + UUID.randomUUID()), HttpMethod.DELETE,
                new HttpEntity<>(authHeaders()), String.class);

        assertEquals(HttpStatus.NOT_FOUND, missing.getStatusCode(), String.valueOf(missing.getBody()));
        assertEquals("ROOT_NOT_FOUND", problemCode(missing.getBody()));
    }

    @Test
    void deletePrimaryRootIsRefusedAndKeepsTheProjection() throws IOException {
        String primary = tempPath("primary-immutable");
        String workspaceId = createWorkspaceOrFail(primary);
        String primaryRootId = getWorkspace(workspaceId).path("roots").get(0).path("id").asText();

        // task-2088: the default root is deletable only after another root becomes the default.
        ResponseEntity<String> refused = restClient.exchange(
                url("/api/v1/workspaces/" + workspaceId + "/roots/" + primaryRootId), HttpMethod.DELETE,
                new HttpEntity<>(authHeaders()), String.class);

        assertEquals(HttpStatus.CONFLICT, refused.getStatusCode(), String.valueOf(refused.getBody()));
        assertEquals("DEFAULT_WORKING_ROOT_IN_USE", problemCode(refused.getBody()));

        JsonNode roots = getWorkspace(workspaceId).path("roots");
        assertEquals(1, roots.size(), "the primary root stays in the projection");
        assertEquals(primaryRootId, roots.get(0).path("id").asText());
        WorkspaceRoot row = workspaceRootRepository.findById(UUID.fromString(primaryRootId)).orElseThrow();
        assertEquals(null, row.getDeletedAt(), "no soft-delete marker is written for the primary root");
    }

    /**
     * PLAN-0641 B12 (M1 tail): the root projection carries a nullable workspace-relative
     * {@code path} so two roots sharing a leaf name stay distinguishable. The primary root
     * and callers without host-path visibility project null.
     */
    @Test
    void rootProjectionCarriesTheWorkspaceRelativePath() throws IOException {
        String host = tempPath("b12-relative");
        String workspaceId = createWorkspaceOrFail(host);
        java.nio.file.Path nested = java.nio.file.Path.of(host, "vendor", "lib");
        Files.createDirectories(nested);

        ResponseEntity<String> added = restClient.exchange(
                url("/api/v1/workspaces/" + workspaceId + "/roots"), HttpMethod.POST,
                entityWithAuth(Map.of("path", nested.toAbsolutePath().toString()), token), String.class);
        assertEquals(HttpStatus.CREATED, added.getStatusCode(), String.valueOf(added.getBody()));

        JsonNode roots = getWorkspace(workspaceId).path("roots");
        assertEquals(2, roots.size());
        assertTrue(roots.get(0).path("path").isNull(),
                "the primary root IS the workspace, so it projects no relative path");
        assertEquals("vendor/lib", roots.get(1).path("path").asText(),
                "secondary roots project the POSIX workspace-relative path (B12)");
    }

    /**
     * PLAN-0641 M2 T3.2 (conservative ruling): while any run in the workspace is still
     * non-terminal, a declaration is refused with 409 ROOT_IN_USE — the new root changes
     * the root set of every later capture, so the in-flight run's rollback target would be
     * incomplete at declaration time.
     */
    @Test
    void declareIsRefusedWhileARunIsInFlight() throws IOException {
        String host = tempPath("root-in-use");
        String workspaceId = createWorkspaceOrFail(host);
        java.nio.file.Path nested = java.nio.file.Path.of(host, "vendor");
        Files.createDirectories(nested);

        chatRunRepository.saveAndFlush(new ChatRun(
                UUID.randomUUID().toString(), UUID.randomUUID().toString(),
                UUID.randomUUID().toString(), workspaceId,
                "idem-" + UUID.randomUUID(), "hash", "openai", "model", "chat", "running"));

        ResponseEntity<String> refused = restClient.exchange(
                url("/api/v1/workspaces/" + workspaceId + "/roots"), HttpMethod.POST,
                entityWithAuth(Map.of("path", nested.toAbsolutePath().toString()), token), String.class);

        assertEquals(HttpStatus.CONFLICT, refused.getStatusCode(), String.valueOf(refused.getBody()));
        assertEquals("ROOT_IN_USE", problemCode(refused.getBody()));
        // The refusal happens before anything is persisted (no partial declaration).
        assertEquals(1, getWorkspace(workspaceId).path("roots").size());
    }

    /** PLAN-0641 M2 T3.3: declaration writes a durable audit row with the relative path. */
    @Test
    void declaringARootWritesADurableAuditRow() throws IOException {
        String host = tempPath("root-audit");
        String workspaceId = createWorkspaceOrFail(host);
        java.nio.file.Path nested = java.nio.file.Path.of(host, "vendor", "lib");
        Files.createDirectories(nested);

        ResponseEntity<String> added = restClient.exchange(
                url("/api/v1/workspaces/" + workspaceId + "/roots"), HttpMethod.POST,
                entityWithAuth(Map.of("path", nested.toAbsolutePath().toString()), token), String.class);
        assertEquals(HttpStatus.CREATED, added.getStatusCode(), String.valueOf(added.getBody()));
        String rootId = objectMapperStatic().readTree(added.getBody()).path("id").asText();

        List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                "SELECT user_id, resource_type, resource_id, details FROM audit_logs "
                        + "WHERE workspace_id = ? AND action = 'workspace_root_declared'",
                UUID.fromString(workspaceId));
        assertEquals(1, rows.size(), "one durable audit row per declaration");
        assertEquals("workspace_root", rows.get(0).get("resource_type"));
        assertEquals(rootId, rows.get(0).get("resource_id"));
        String details = String.valueOf(rows.get(0).get("details"));
        assertTrue(details.contains("path=vendor/lib"),
                "audit detail carries the workspace-relative path, not the host path: " + details);
        assertTrue(!details.contains(host),
                "audit detail must never embed the host-absolute path: " + details);
    }

    @Test
    void executionSpecRootsAreAbsoluteAndOrdered() throws IOException {
        // PLAN-0641 T7.5/T7.2：Runtime declared-root 真相来自 execution-spec roots[]；
        // 这里锁住 false-red 现场（roots 列曾为空 -> Runtime capture 400 -> declared slice degraded）。
        String base = tempPath("spec-roots");
        String nested = base + java.io.File.separator + "vendor" + java.io.File.separator + "lib";
        assertTrue(new java.io.File(nested).mkdirs());
        ResponseEntity<String> created = createWorkspace(java.util.List.of(base, nested));
        assertEquals(HttpStatus.CREATED, created.getStatusCode(), String.valueOf(created.getBody()));
        String workspaceId = idOf(created.getBody());

        JsonNode roots = objectMapper.readTree(
                executionSpecService.findCurrentExecutionSpec(workspaceId).getRoots());
        assertEquals(2, roots.size());
        String primaryRootId = getWorkspace(workspaceId).path("roots").get(0).path("id").asText();
        assertEquals(primaryRootId, roots.get(0).path("rootId").asText());
        assertEquals(lexical(base), roots.get(0).path("hostPath").asText());
        assertNotEquals(primaryRootId, roots.get(1).path("rootId").asText());
        assertEquals(lexical(nested), roots.get(1).path("hostPath").asText());
    }
}
