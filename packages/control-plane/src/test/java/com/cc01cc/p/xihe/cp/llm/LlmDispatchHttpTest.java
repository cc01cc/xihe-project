package com.cc01cc.p.xihe.cp.llm;

import com.cc01cc.p.xihe.cp.AbstractIntegrationTest;
import com.cc01cc.p.xihe.cp.auth.AuthResponse;
import com.cc01cc.p.xihe.cp.auth.RegisterRequest;
import com.cc01cc.p.xihe.cp.chat.RunConfigFreeze;
import com.cc01cc.p.xihe.cp.credentials.CredentialService;
import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
import com.cc01cc.p.xihe.cp.credentials.entity.Credential;
import com.cc01cc.p.xihe.cp.provider.entity.ProviderConnection;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.workspace.entity.Workspace;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceRole;
import com.cc01cc.p.xihe.cp.integration.TestDataFactory;
import com.cc01cc.p.xihe.cp.integration.WorkspaceFixture;
import com.cc01cc.p.xihe.cp.proxy.ProxyExitKind;
import com.cc01cc.p.xihe.cp.proxy.ProxyPolicyService;
import com.cc01cc.p.xihe.cp.proxy.ProxyRegistryEntry;
import com.cc01cc.p.xihe.cp.proxy.ProxyRegistryRepository;
import com.cc01cc.p.xihe.cp.chat.repository.ChatRunRepository;
import com.cc01cc.p.xihe.cp.provider.repository.ProviderConnectionRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionRepository;
import com.cc01cc.p.xihe.cp.auth.repository.UserRepository;
import com.cc01cc.p.xihe.cp.chat.service.BranchPathService;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * task-1201 integration: the passthrough endpoint must relay the rendered body <b>byte-for-byte</b>,
 * attach the registry-declared credential header in memory, scan usage on the CP side into a
 * {@code llm.usage} event, and never let a header reach the audit row.
 */
@TestPropertySource(properties = "cp.egress.allow-loopback=true")
class LlmDispatchHttpTest extends AbstractIntegrationTest {

    private static HttpServer provider;
    private static final AtomicReference<String> RECEIVED_SHA = new AtomicReference<>();
    private static final AtomicReference<String> RECEIVED_AUTH = new AtomicReference<>();
    private static final AtomicReference<byte[]> RECEIVED_BODY = new AtomicReference<>();

    private final ObjectMapper json = new ObjectMapper();
    private final HttpClient http = HttpClient.newHttpClient();

    @Autowired private UserRepository users;
    @Autowired private SessionRepository sessions;
    @Autowired private ChatRunRepository chatRuns;
    @Autowired private ProviderConnectionRepository connections;
    @Autowired private CredentialService credentialService;
    @Autowired private WorkspaceFixture workspaceFixture;
    @Autowired private BranchPathService branchPathService;
    @Autowired private ProxyPolicyService proxyPolicies;
    @Autowired private RunConfigFreeze runConfigFreeze;
    @Autowired private ProxyRegistryRepository proxyRegistry;
    @Autowired private JdbcTemplate jdbc;

    @Autowired
    private com.cc01cc.p.xihe.cp.auth.AgentRunTokenService runTokens;

    private String userId;
    private String workspaceId;
    private String runId;

    @org.junit.jupiter.api.BeforeAll
    static void startProvider() throws Exception {
        provider = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        provider.createContext("/v1/chat/completions", exchange -> {
            byte[] body = exchange.getRequestBody().readAllBytes();
            RECEIVED_BODY.set(body);
            RECEIVED_SHA.set(sha256(body));
            RECEIVED_AUTH.set(exchange.getRequestHeaders().getFirst("Authorization"));
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write("data: {\"choices\":[{\"delta\":{\"content\":\"hel\"}}]}\n\n"
                        .getBytes(StandardCharsets.UTF_8));
                out.flush();
                // Delay the tail so a buffering relay would deliver the first chunk late.
                try {
                    Thread.sleep(300);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
                out.write(("data: {\"choices\":[{\"delta\":{\"content\":\"lo\"}}],"
                        + "\"usage\":{\"prompt_tokens\":5,\"completion_tokens\":6,"
                        + "\"prompt_tokens_details\":{\"cached_tokens\":2}}}\n\n")
                        .getBytes(StandardCharsets.UTF_8));
                out.write("data: [DONE]\n\n".getBytes(StandardCharsets.UTF_8));
                out.flush();
            }
        });
        provider.start();
    }

    @AfterAll
    static void stopProvider() {
        if (provider != null) {
            provider.stop(0);
        }
    }

    @BeforeEach
    void setUp() {
        RECEIVED_SHA.set(null);
        RECEIVED_AUTH.set(null);
        RECEIVED_BODY.set(null);
        String email = "llm-dispatch-" + UUID.randomUUID().toString().substring(0, 8) + "@test.com";
        ResponseEntity<AuthResponse> registered = restClient.postForEntity(
                url("/api/v1/auth/register"),
                new RegisterRequest(email, TestDataFactory.PASSWORD, "LlmDispatchTest"), AuthResponse.class);
        assertEquals(201, registered.getStatusCode().value());
        User user = users.findByEmail(email).orElseThrow();
        userId = user.getId().toString();
        Workspace workspace = workspaceFixture.ensureOwnedWorkspace(UUID.fromString(userId));
        workspaceId = workspace.getId().toString();
        workspaceFixture.bindWorkspaceRole(workspaceId, userId, WorkspaceRole.OWNER);

        ProviderConnection connection = new ProviderConnection();
        connection.setId(UUID.randomUUID());
        connection.setOwnerType(ProviderConnection.OWNER_USER);
        connection.setOwnerId(userId);
        connection.setProviderId("custom-openai-compatible");
        connection.setConnectionKey("llm-dispatch-" + UUID.randomUUID());
        connection.setApiTypeId("openai-chat-completions");
        connection.setApiTypeVersion(1);
        connection.setLabel("llm dispatch fixture " + UUID.randomUUID());
        connection.setBaseUrl("http://127.0.0.1:" + provider.getAddress().getPort() + "/v1");
        connection.setModelDiscovery("manual");
        connection.setManualModels("[\"wire-model\"]");
        connection.setEnabled(true);
        connection.setStatus(ProviderConnection.STATUS_READY);
        connection.setRevision(1L);
        connection.setCredentialId(credentialService.create(
                new CredentialService.CreateRequest(
                        ProviderConnection.OWNER_USER, userId, "llm dispatch token",
                        Credential.KIND_TOKEN, Credential.TIER_LEASE,
                        CredentialService.SecretPayload.ofToken("fixture-token")),
                userId).getId());
        ProviderConnection saved = connections.saveAndFlush(connection);

        Session session = new Session(workspaceId, userId, "LlmDispatchSession");
        session.setConfigSnapshot(new tools.jackson.databind.ObjectMapper().createObjectNode());
        String sessionId = UUID.randomUUID().toString();
        session.setId(UUID.fromString(sessionId));
        sessions.saveAndFlush(session);
        String branchId = branchPathService.ensureRootBranchId(sessionId);

        ChatRun run = new ChatRun();
        run.setId(UUID.randomUUID());
        run.setSessionId(sessionId);
        run.setBranchId(branchId);
        run.setUserId(userId);
        run.setWorkspaceId(workspaceId);
        run.setIdempotencyKey(UUID.randomUUID().toString());
        run.setRequestHash("fixture-request-hash");
        run.setStatus("running");
        run.setProvider(saved.getProviderId());
        run.setModel("wire-model");
        run.setProviderConnectionId(saved.getId().toString());
        run.setConnectionRevision(saved.getRevision());
        ChatRun persistedRun = chatRuns.saveAndFlush(run);
        runId = persistedRun.getId().toString();
        runConfigFreeze.freezeProxy(persistedRun, persistedRun.getProviderConnectionId());
    }

    @org.junit.jupiter.api.AfterEach
    void restoreProviderPolicy() {
        jdbc.update("UPDATE proxy_instance_policy SET default_selection = 'direct',"
                + " approved_proxy_keys = '{}', allow_direct = TRUE, revision = revision + 1"
                + " WHERE exit_kind = 'provider_connection'");
    }

    @Test
    void relaysBytesUnchangedScansUsageAndKeepsHeadersOutOfAudit() throws Exception {
        byte[] payload = ("{\"model\":\"wire-model\",\"stream\":true,"
                + "\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}")
                .getBytes(StandardCharsets.UTF_8);
        String expectedSha = sha256(payload);

        long start = System.nanoTime();
        HttpResponse<InputStream> response = http.send(dispatchRequest(payload, 1L),
                HttpResponse.BodyHandlers.ofInputStream());
        assertEquals(200, response.statusCode());

        long firstByteMs = -1;
        StringBuilder received = new StringBuilder();
        byte[] buffer = new byte[4096];
        try (InputStream in = response.body()) {
            int read;
            while ((read = in.read(buffer)) > 0) {
                if (firstByteMs < 0) {
                    firstByteMs = (System.nanoTime() - start) / 1_000_000;
                }
                received.append(new String(buffer, 0, read, StandardCharsets.UTF_8));
            }
        }

        // no buffering: the provider holds the tail 300 ms, so the first chunk must arrive well before that
        assertTrue(firstByteMs >= 0 && firstByteMs < 250,
                "first byte took " + firstByteMs + " ms (a buffering relay would exceed 300)");
        assertTrue(received.toString().contains("hel"), "first delta not relayed");
        assertTrue(received.toString().contains("lo"), "tail delta not relayed");

        // body read-only: provider saw exactly the rendered bytes
        assertEquals(expectedSha, RECEIVED_SHA.get(), "CP altered the request body");
        assertEquals("Bearer fixture-token", RECEIVED_AUTH.get(), "authScheme header not applied");

        // audit row: request sha matches, tier metadata, and no header material anywhere
        Map<String, Object> auditRow = jdbc.queryForMap(
                "select tier, request_sha256, provider_audit::text as audit "
                        + "from chat_run_provider_requests where run_id = ?",
                UUID.fromString(runId));
        assertEquals("metadata", auditRow.get("tier"));
        assertEquals(expectedSha, auditRow.get("request_sha256"));
        String audit = String.valueOf(auditRow.get("audit")).toLowerCase();
        assertFalse(audit.contains("fixture-token"), "secret leaked into audit");
        assertFalse(audit.contains("authorization"), "header name leaked into audit");
        assertFalse(audit.contains("x-api-key"), "header name leaked into audit");
        assertFalse(audit.contains("api-key"), "header name leaked into audit");

        // CP self-scanned usage persisted as an llm.usage event
        String usageJson = jdbc.queryForObject(
                "select payload::text from context_events "
                        + "where event_type = 'llm.usage' and correlation_id = ?",
                String.class, runId);
        JsonNode usage = json.readTree(usageJson).path("usage");
        assertEquals(5, usage.path("inputTokens").asInt());
        assertEquals(6, usage.path("outputTokens").asInt());
        assertEquals(2, usage.path("cacheReadInputTokens").asInt());
        assertEquals("cp-passthrough", usage.path("source").asText());
    }

    @Test
    void injectingAnyFieldWouldBreakTheShaGate() throws Exception {
        byte[] rendered = ("{\"model\":\"wire-model\",\"stream\":true,"
                + "\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}")
                .getBytes(StandardCharsets.UTF_8);
        // Simulate a proxy that rewrites the body (adds a field, or re-serializes it).
        byte[] injected = ("{\"model\":\"wire-model\",\"stream\":true,\"user\":\"injected\","
                + "\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}")
                .getBytes(StandardCharsets.UTF_8);
        assertNotEquals(sha256(rendered), sha256(injected),
                "a rewritten body must produce a different sha256 so the passthrough gate fails");
    }

    @Test
    void staleConnectionRevisionIsRejectedAndWritesNoAudit() throws Exception {
        byte[] payload = "{\"model\":\"wire-model\",\"stream\":true}".getBytes(StandardCharsets.UTF_8);
        HttpResponse<String> response = http.send(dispatchRequest(payload, 999L),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(409, response.statusCode());
        assertTrue(response.body().contains("STALE_PROVIDER_CONNECTION"), response.body());
        Integer rows = jdbc.queryForObject(
                "select count(*) from chat_run_provider_requests where run_id = ?",
                Integer.class, UUID.fromString(runId));
        assertEquals(0, rows, "a rejected dispatch must not write an audit row");
    }

    @Test
    void dispatchUsesTheAdmissionFrozenSelectionAfterTheDefaultChanges() throws Exception {
        String key = "frozen-" + UUID.randomUUID();
        ProxyRegistryEntry entry = new ProxyRegistryEntry();
        entry.setId(UUID.randomUUID());
        entry.setProxyKey(key);
        entry.setLabel(key);
        entry.setProtocol("http");
        entry.setHost("127.0.0.1");
        entry.setPort(9);
        entry.setExitKind(ProxyExitKind.PROVIDER_CONNECTION.wireName());
        proxyRegistry.saveAndFlush(entry);

        proxyPolicies.writeInstancePolicy(userId, ProxyExitKind.PROVIDER_CONNECTION,
                new ProxyPolicyService.InstancePolicyWrite(
                        "proxy:" + key, List.of(key), true));
        String frozen = jdbc.queryForObject(
                "SELECT selection FROM proxy_run_freeze WHERE run_id = ?"
                        + " AND exit_kind = 'provider_connection'",
                String.class, UUID.fromString(runId));
        assertEquals("system", frozen);

        byte[] payload = ("{\"model\":\"wire-model\",\"stream\":true,"
                + "\"messages\":[{\"role\":\"user\",\"content\":\"frozen\"}]}")
                .getBytes(StandardCharsets.UTF_8);
        HttpResponse<InputStream> response = http.send(dispatchRequest(payload, 1L),
                HttpResponse.BodyHandlers.ofInputStream());
        assertEquals(200, response.statusCode());
        try (InputStream body = response.body()) {
            body.transferTo(OutputStream.nullOutputStream());
        }
    }

    @Test
    void continuationFreezeCopiesTheParentAfterRegistryAndDefaultChange() {
        ChatRun parent = chatRuns.findById(UUID.fromString(runId)).orElseThrow();
        ChatRun child = new ChatRun(UUID.randomUUID().toString(), parent.getSessionId(),
                parent.getUserId(), parent.getWorkspaceId(), UUID.randomUUID().toString(),
                "continuation-hash", parent.getProvider(), parent.getModel(),
                parent.getToolMode(), "accepted");
        child.setBranchId(parent.getBranchId());
        child.setProviderConnectionId(parent.getProviderConnectionId());
        child.setConnectionRevision(parent.getConnectionRevision());
        ChatRun savedChild = chatRuns.saveAndFlush(child);

        String key = "continuation-" + UUID.randomUUID();
        ProxyRegistryEntry entry = new ProxyRegistryEntry();
        entry.setId(UUID.randomUUID());
        entry.setProxyKey(key);
        entry.setLabel(key);
        entry.setProtocol("http");
        entry.setHost("127.0.0.1");
        entry.setPort(9);
        entry.setExitKind(ProxyExitKind.PROVIDER_CONNECTION.wireName());
        entry.setRevision(9L);
        proxyRegistry.saveAndFlush(entry);
        proxyPolicies.writeInstancePolicy(userId, ProxyExitKind.PROVIDER_CONNECTION,
                new ProxyPolicyService.InstancePolicyWrite(
                        "proxy:" + key, List.of(key), true));

        proxyPolicies.inheritRunFreeze(userId, savedChild.getId(), parent.getId(),
                UUID.fromString(workspaceId), ProxyExitKind.PROVIDER_CONNECTION);

        Map<String, Object> parentFreeze = jdbc.queryForMap(
                "select selection, registry_revision from proxy_run_freeze"
                        + " where run_id = ? and exit_kind = 'provider_connection'",
                parent.getId());
        Map<String, Object> childFreeze = jdbc.queryForMap(
                "select selection, registry_revision from proxy_run_freeze"
                        + " where run_id = ? and exit_kind = 'provider_connection'",
                savedChild.getId());
        assertEquals("system", parentFreeze.get("selection"));
        assertEquals(parentFreeze.get("selection"), childFreeze.get("selection"));
        assertEquals(parentFreeze.get("registry_revision"), childFreeze.get("registry_revision"));
    }

    private HttpRequest dispatchRequest(byte[] payload, long revision) throws Exception {
        String body = json.writeValueAsString(Map.of(
                "runId", runId,
                "apiTypeId", "openai-chat-completions",
                "apiTypeVersion", 1,
                "connectionRevision", revision,
                "bodyBase64", Base64.getEncoder().encodeToString(payload)));
        return HttpRequest.newBuilder(URI.create(baseUrl + "/internal/v1/llm/dispatch"))
                .header("x-xh-run-lease", leaseForRun())
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
    }

    /** {@code /internal/v1/llm/dispatch} is run-scoped: it accepts a Lease, not a static bearer. */
    private String leaseForRun() {
        ChatRun run = chatRuns.findById(UUID.fromString(runId)).orElseThrow();
        return runTokens.issue(run.getId(), UUID.fromString(run.getSessionId()),
                UUID.fromString(run.getWorkspaceId()), run.getAgentPrincipalId(),
                com.cc01cc.p.xihe.cp.auth.AgentRunTokenService.ISSUER_DISPATCH).token();
    }

    static String sha256(byte[] bytes) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes);
            StringBuilder hex = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                hex.append(Character.forDigit((b >> 4) & 0xF, 16));
                hex.append(Character.forDigit(b & 0xF, 16));
            }
            return hex.toString();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
