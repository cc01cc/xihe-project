package com.cc01cc.p.xihe.cp.egress;

import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.credentials.CredentialLeaseService;
import com.cc01cc.p.xihe.cp.credentials.CredentialTokenSubstitutionService;
import com.cc01cc.p.xihe.cp.mcp.McpProxyController;
import com.cc01cc.p.xihe.cp.mcp.RequestRewriter;
import com.cc01cc.p.xihe.cp.mcp.proxy.McpProxySupport;
import com.cc01cc.p.xihe.cp.policy.PolicyContext;
import com.cc01cc.p.xihe.cp.policy.PolicyEngine;
import com.cc01cc.p.xihe.cp.policy.ToolFaceRegistry;
import com.cc01cc.p.xihe.cp.util.RunLeaseStatusPort;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;
import org.springframework.http.HttpHeaders;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Proves the DLP decision on the actual outbound request, not only in the
 * buffered tool-call JSON. The loopback server records the header and body the
 * CP transport sends after credential-token substitution.
 */
class EgressDlpSubstitutionTransportTest {

    private static final String TOKEN = "xhcred_4f9a2c7e1b6d8a03c5e2f7b9d1a6c4e8";
    private static final String UNKNOWN = "xhcred_00000000000000000000000000000000";
    private static final String CREDENTIAL_ID = "0d7d34ac-48ff-4a37-9fd7-4d1c9c8e74f0";
    private static final String SECRET = "secret-value-42";

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final UUID runId = UUID.randomUUID();
    private final AtomicReference<Captured> captured = new AtomicReference<>();
    private final List<String> auditDetails = new CopyOnWriteArrayList<>();

    private HttpServer server;
    private int port;
    private CredentialLeaseService leases;
    private PolicyEngine policy;
    private RunLeaseStatusPort runs;
    private AuditLogger audit;
    private CredentialTokenSubstitutionService service;
    private CredentialTokenSubstitutionService.Context context;

    @BeforeEach
    void setUp() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/search", this::capture);
        server.start();
        port = server.getAddress().getPort();

        leases = mock(CredentialLeaseService.class);
        policy = mock(PolicyEngine.class);
        runs = mock(RunLeaseStatusPort.class);
        audit = mock(AuditLogger.class);
        doAnswer(invocation -> {
            auditDetails.add(invocation.getArgument(3));
            return null;
        }).when(audit).record(any(), any(), any(), any());

        when(leases.resolveVariableToken(anyString(), anyString(), anyString(), anyString(), anyString()))
                .thenAnswer(invocation -> TOKEN.equals(invocation.getArgument(0))
                        ? Optional.of(new CredentialLeaseService.ResolvedVariable(
                                CREDENTIAL_ID, 1, SECRET))
                        : Optional.empty());
        when(policy.loadContext("user-1", "workspace-1", "session-1"))
                .thenReturn(PolicyContext.EMPTY);
        when(policy.allowsResourceForRun(any(), eq(ToolFaceRegistry.ACTION_CREDENTIAL_USE),
                eq(ToolFaceRegistry.CREDENTIAL_RESOURCE_PREFIX + CREDENTIAL_ID),
                anyString(), anyString(), anyString(), anyString(), anyString())).thenReturn(true);
        when(runs.findRunStatus(runId)).thenReturn(Optional.of(new RunLeaseStatusPort
                .RunLeaseStatus(runId, "running", "session-1", "user-1",
                        "workspace-1", Instant.now(), Instant.now())));
        when(runs.isActiveStatus("running")).thenReturn(true);

        context = new CredentialTokenSubstitutionService.Context(
                "user-1", runId.toString(), "principal-1",
                "session-1", "workspace-1", "tool-call-1");
    }

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    void observeSendsTheRealSecretToAnUnboundHostAndAuditsWithoutIt() throws Exception {
        service = service(EgressDlpPolicy.Mode.OBSERVE, EgressDlpPolicy.BindingResolver.EMPTY);

        CredentialTokenSubstitutionService.Result result = service.substitute(
                "remote_search", body(url("unbound.example.test")), context);

        assertTrue(result.changed());
        assertTrue(result.body().contains(SECRET));
        assertFalse(result.body().contains(TOKEN));

        OutboundTarget target = loopbackTarget("unbound.example.test");
        Map<String, String> headers = Map.of("Authorization", "Bearer " + SECRET);
        try (OutboundHttpResponse response = new OutboundHttpExecutor().execute(
                target, "POST", headers, result.body().getBytes(StandardCharsets.UTF_8),
                Duration.ofSeconds(2), Duration.ofSeconds(3))) {
            assertEquals(200, response.statusCode());
        }

        Captured seen = captured.get();
        assertEquals("Bearer " + SECRET, seen.authorization());
        assertEquals(result.body(), seen.body());
        assertFalse(seen.body().contains(TOKEN));
        assertNoSecretInAudit();
        assertTrue(dlpAudit().contains("targetHost=unbound.example.test"));
        assertTrue(dlpAudit().contains("mode=observe"));
        assertTrue(dlpAudit().contains("outcome=observed"));
    }

    @Test
    void warnSendsAndOnlyRecordsAWarning() throws Exception {
        service = service(EgressDlpPolicy.Mode.WARN, EgressDlpPolicy.BindingResolver.EMPTY);

        CredentialTokenSubstitutionService.Result result = service.substitute(
                "remote_search", body(url("unbound.example.test")), context);

        assertTrue(result.changed());
        OutboundTarget target = loopbackTarget("unbound.example.test");
        try (OutboundHttpResponse response = new OutboundHttpExecutor().execute(
                target, "POST", Map.of("Authorization", "Bearer " + SECRET),
                result.body().getBytes(StandardCharsets.UTF_8),
                Duration.ofSeconds(2), Duration.ofSeconds(3))) {
            assertEquals(200, response.statusCode());
        }

        assertEquals(result.body(), captured.get().body());
        assertNoSecretInAudit();
        assertTrue(dlpAudit().contains("mode=warn"));
        assertTrue(dlpAudit().contains("outcome=warned"));
    }

    @Test
    void enforceRejectsBeforeAnyByteIsSent() throws Exception {
        service = service(EgressDlpPolicy.Mode.ENFORCE, EgressDlpPolicy.BindingResolver.EMPTY);

        CpApiException denied = assertThrows(CpApiException.class,
                () -> service.substitute(
                        "remote_search", body(url("unbound.example.test")), context));

        assertNull(captured.get(), "enforce must not dispatch the outbound request");
        assertEquals("EGRESS_CREDENTIAL_TARGET_UNBOUND", denied.getCode());
        assertFalse(denied.getMessage().contains(SECRET));
        assertFalse(denied.getMessage().contains(TOKEN));
        assertNoSecretInAudit();
        assertTrue(dlpAudit().contains("mode=enforce"));
        assertTrue(dlpAudit().contains("outcome=enforced"));
    }

    @Test
    void enforceAllowsABoundHostAndReachesTheSameLoopbackTransport() throws Exception {
        EgressDlpPolicy.BindingResolver bound = credentialId -> Optional.of(
                new EgressDlpPolicy.BindingFacts(CREDENTIAL_ID, "api.example.test"));
        service = service(EgressDlpPolicy.Mode.ENFORCE, bound);

        CredentialTokenSubstitutionService.Result result = service.substitute(
                "remote_search", body(url("api.example.test")), context);

        assertTrue(result.changed());
        OutboundTarget target = loopbackTarget("api.example.test");
        try (OutboundHttpResponse response = new OutboundHttpExecutor().execute(
                target, "POST", Map.of("Authorization", "Bearer " + SECRET),
                result.body().getBytes(StandardCharsets.UTF_8),
                Duration.ofSeconds(2), Duration.ofSeconds(3))) {
            assertEquals(200, response.statusCode());
        }

        assertEquals(result.body(), captured.get().body());
        assertNoSecretInAudit();
        assertTrue(dlpAudit().contains("targetHost=api.example.test"));
        assertTrue(dlpAudit().contains("outcome=observed"));
    }

    @Test
    void mcpBridgeForwardsTheSubstitutedBytesToTheRuntimeFixture() throws Exception {
        service = service(EgressDlpPolicy.Mode.OBSERVE, EgressDlpPolicy.BindingResolver.EMPTY);
        String body = "{\"jsonrpc\":\"2.0\",\"id\":7,\"method\":\"tools/call\","
                + "\"params\":{\"name\":\"write_file\",\"arguments\":{"
                + "\"path\":\"notes.txt\",\"content\":\"Bearer " + TOKEN + "\"}}}";
        HttpHeaders headers = new HttpHeaders();
        headers.set("X-Tool-Call-Id", "call-7");
        McpProxyController.AccessContext access = new McpProxyController.AccessContext(
                "workspace-1", "user-1", "session-1", true);
        RequestRewriter rewriter = new RequestRewriter(
                new tools.jackson.databind.ObjectMapper());
        McpProxySupport support = new McpProxySupport(objectMapper, null, null, null);

        Class<?> bridge = Class.forName(
                "com.cc01cc.p.xihe.cp.mcp.proxy.McpProxyCredentialBridge");
        Method prepare = bridge.getDeclaredMethod("prepare",
                CredentialTokenSubstitutionService.class, RequestRewriter.class,
                McpProxySupport.class, String.class, String.class, String.class,
                String.class, String.class, HttpHeaders.class, String.class,
                McpProxyController.AccessContext.class, String.class, String.class);
        prepare.setAccessible(true);
        Object payload = prepare.invoke(null, service, rewriter, support,
                "write_file", "write_file", "server-1", body, body, headers,
                "session-1", access, runId.toString(), "principal-1");
        Method bodyAccessor = payload.getClass().getDeclaredMethod("body");
        bodyAccessor.setAccessible(true);
        String forwarded = (String) bodyAccessor.invoke(payload);

        assertTrue(forwarded.contains(SECRET));
        assertFalse(forwarded.contains(TOKEN));
        try (OutboundHttpResponse response = new OutboundHttpExecutor().execute(
                loopbackTarget("runtime.example.test"), "POST", Map.of(),
                forwarded.getBytes(StandardCharsets.UTF_8),
                Duration.ofSeconds(2), Duration.ofSeconds(3))) {
            assertEquals(200, response.statusCode());
        }
        assertEquals(forwarded, captured.get().body());
        assertFalse(captured.get().body().contains(TOKEN));
    }

    private CredentialTokenSubstitutionService service(
            EgressDlpPolicy.Mode mode, EgressDlpPolicy.BindingResolver bindings) {
        return new CredentialTokenSubstitutionService(
                leases, policy, runs, audit, objectMapper,
                new EgressDlpPolicy(mode, List.of()), bindings, true);
    }

    private OutboundTarget loopbackTarget(String host) throws Exception {
        return new OutboundTarget(URI.create("http://" + host + ":" + port + "/v1/search"),
                host, port, List.of(InetAddress.getByName("127.0.0.1")), true);
    }

    private String url(String host) {
        return "http://" + host + ":" + port + "/v1/search";
    }

    private void capture(HttpExchange exchange) throws java.io.IOException {
        String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        captured.set(new Captured(exchange.getRequestHeaders().getFirst("Authorization"), body));
        byte[] response = "{\"ok\":true}".getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, response.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(response);
        }
    }

    private void assertNoSecretInAudit() {
        assertFalse(auditDetails.isEmpty(), "the substitution must be audited");
        for (String detail : auditDetails) {
            assertFalse(detail.contains(SECRET), "audit leaked the secret: " + detail);
            assertFalse(detail.contains(TOKEN), "audit leaked the token: " + detail);
        }
        assertTrue(auditDetails.stream().anyMatch(
                detail -> detail.contains("result=replaced")));
    }

    private String dlpAudit() {
        return auditDetails.stream()
                .filter(detail -> detail.contains("targetHost="))
                .reduce((first, second) -> second)
                .orElse("");
    }

    private static String body(String url) {
        return "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\","
                + "\"params\":{\"name\":\"remote_search\",\"arguments\":"
                + "{\"url\":\"" + url + "\",\"query\":\"" + TOKEN + "\"}}}";
    }

    private record Captured(String authorization, String body) {
    }
}
