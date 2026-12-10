package com.cc01cc.p.xihe.cp.mcp;


import com.cc01cc.p.xihe.cp.AbstractReusableIntegrationTest;
import com.cc01cc.p.xihe.cp.auth.AuthResponse;
import com.cc01cc.p.xihe.cp.auth.RegisterRequest;
import com.cc01cc.p.xihe.cp.credentials.CredentialService;
import com.cc01cc.p.xihe.cp.credentials.entity.Credential;
import com.cc01cc.p.xihe.cp.policy.entity.GrantPreset;
import com.cc01cc.p.xihe.cp.policy.entity.GrantPresetBinding;
import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.integration.TestDataFactory;
import com.cc01cc.p.xihe.cp.policy.AccessScope;
import com.cc01cc.p.xihe.cp.policy.AuthzContext;
import com.cc01cc.p.xihe.cp.policy.SystemGrantPresetCatalog;
import com.cc01cc.p.xihe.cp.audit.repository.AuditLogRepository;
import com.cc01cc.p.xihe.cp.policy.repository.GrantPresetBindingRepository;
import com.cc01cc.p.xihe.cp.policy.repository.GrantPresetRepository;
import com.cc01cc.p.xihe.cp.auth.repository.UserRepository;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * task-1493: the five instance MCP registry endpoints over real HTTP (real Tomcat + real PG +
 * Flyway V197), including the three probe outcomes.
 *
 * <p>Every assertion pins both the status and the problem code, so "it failed somehow" cannot pass
 * for "the contract's rule fired". The probe cases use a JDK {@link HttpServer} on loopback (the
 * outbound gate allows plain http only for loopback) and a closed port for the unreachable case.</p>
 */
class InstanceMcpControllerIntegrationTest extends AbstractReusableIntegrationTest {

    private static final String REGISTRY = "/api/v1/instance/mcp";
    private static final String READY_PATH = "/mcp-ready";
    private static final String AUTH_PATH = "/mcp-auth";

    @Autowired private AuthzContext authzContext;
    @Autowired private GrantPresetRepository roleRepository;
    @Autowired private GrantPresetBindingRepository bindingRepository;
    @Autowired private CredentialService credentialService;
    @Autowired private UserRepository userRepository;
    @Autowired private AuditLogRepository auditLogRepository;
    @Autowired private ObjectMapper objectMapper;

    private UUID adminId;
    private String adminToken;

    @Test
    void createListUpdateDeleteRoundTripAndAudit() throws Exception {
        registerAdmin("crud");
        HttpServer server = startStub();
        try {
            String endpoint = "http://127.0.0.1:" + server.getAddress().getPort() + READY_PATH;

            ResponseEntity<String> empty = exchange(adminToken, HttpMethod.GET, REGISTRY, null);
            assertEquals(HttpStatus.OK, empty.getStatusCode(), empty.getBody());
            assertEquals(0, parse(empty.getBody()).path("count").asInt());

            ResponseEntity<String> denied = exchange(plainToken("crud-plain"), HttpMethod.GET, REGISTRY, null);
            assertEquals(HttpStatus.FORBIDDEN, denied.getStatusCode(),
                    "the registry carries egress endpoints; the read face is admin-only too");
            assertEquals("FORBIDDEN", problemCode(denied));

            UUID credentialId = seedInstanceCredential("mcp-cred");
            Map<String, Object> create = new LinkedHashMap<>();
            create.put("name", "local-fake");
            create.put("transport", "http");
            create.put("url", endpoint);
            create.put("credentialId", credentialId.toString());
            ResponseEntity<String> created = exchange(adminToken, HttpMethod.POST, REGISTRY, create);
            assertEquals(HttpStatus.CREATED, created.getStatusCode(), created.getBody());
            JsonNode row = parse(created.getBody());
            assertEquals("local-fake", row.path("name").asText());
            assertEquals("http", row.path("transport").asText());
            assertEquals(endpoint, row.path("url").asText());
            assertTrue(row.path("enabled").asBoolean());
            assertEquals(credentialId.toString(), row.path("credentialId").asText());
            assertEquals("instance", row.path("credentialScope").asText());

            ResponseEntity<String> duplicate = exchange(adminToken, HttpMethod.POST, REGISTRY, create);
            assertEquals(HttpStatus.CONFLICT, duplicate.getStatusCode());
            assertEquals("MCP_SERVER_EXISTS", problemCode(duplicate));

            Map<String, Object> plainHttp = new LinkedHashMap<>();
            plainHttp.put("name", "plain-http");
            plainHttp.put("transport", "http");
            plainHttp.put("url", "http://example.com/mcp");
            ResponseEntity<String> refused = exchange(adminToken, HttpMethod.POST, REGISTRY, plainHttp);
            assertEquals(HttpStatus.BAD_REQUEST, refused.getStatusCode());
            assertEquals("MCP_ENDPOINT_NOT_ALLOWED", problemCode(refused));

            Map<String, Object> remoteWithStdioFields = new LinkedHashMap<>();
            remoteWithStdioFields.put("name", "remote-with-stdio-fields");
            remoteWithStdioFields.put("transport", "http");
            remoteWithStdioFields.put("url", endpoint);
            remoteWithStdioFields.put("command", "npx");
            remoteWithStdioFields.put("args", List.of("server.js"));
            ResponseEntity<String> invalidTransportFields =
                    exchange(adminToken, HttpMethod.POST, REGISTRY, remoteWithStdioFields);
            assertEquals(HttpStatus.BAD_REQUEST, invalidTransportFields.getStatusCode());
            JsonNode invalidTransportProblem = parse(invalidTransportFields.getBody());
            assertEquals("INVALID_REQUEST", invalidTransportProblem.path("code").asText());
            assertTrue(invalidTransportProblem.path("detail").asText().contains("command, args"));
            assertTrue(invalidTransportProblem.path("detail").asText().contains("transport=http"));

            Map<String, Object> unknownCredential = new LinkedHashMap<>();
            unknownCredential.put("name", "bad-credential");
            unknownCredential.put("transport", "http");
            unknownCredential.put("url", endpoint);
            unknownCredential.put("credentialId", UUID.randomUUID().toString());
            ResponseEntity<String> missing = exchange(adminToken, HttpMethod.POST, REGISTRY, unknownCredential);
            assertEquals(HttpStatus.NOT_FOUND, missing.getStatusCode());
            assertEquals("CREDENTIAL_NOT_FOUND", problemCode(missing));

            Map<String, Object> patch = new LinkedHashMap<>();
            patch.put("enabled", false);
            patch.put("toolAllowlist", List.of("echo"));
            JdkResponse updated = patch("/api/v1/instance/mcp/local-fake", patch);
            assertEquals(200, updated.status(), updated.body());
            JsonNode updatedRow = parse(updated.body());
            assertFalse(updatedRow.path("enabled").asBoolean());
            assertEquals("echo", updatedRow.path("toolAllowlist").get(0).asText());

            ResponseEntity<String> listed = exchange(adminToken, HttpMethod.GET, REGISTRY, null);
            assertEquals(1, parse(listed.getBody()).path("count").asInt());

            ResponseEntity<String> deleted = exchange(adminToken, HttpMethod.DELETE,
                    REGISTRY + "/local-fake", null);
            assertEquals(HttpStatus.NO_CONTENT, deleted.getStatusCode());
            ResponseEntity<String> second = exchange(adminToken, HttpMethod.DELETE,
                    REGISTRY + "/local-fake", null);
            assertEquals(HttpStatus.NOT_FOUND, second.getStatusCode());
            assertEquals("MCP_SERVER_NOT_FOUND", problemCode(second));

            List<String> actions = auditLogRepository.findByUserIdOrderByCreatedAtDesc(adminId.toString())
                    .stream().map(row2 -> row2.getAction()).toList();
            assertTrue(actions.contains("mcp_server_created"), actions.toString());
            assertTrue(actions.contains("mcp_server_updated"), actions.toString());
            assertTrue(actions.contains("mcp_server_deleted"), actions.toString());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void probeDistinguishesReadyCredentialRequiredAndUnreachable() throws Exception {
        registerAdmin("probe");
        HttpServer server = startStub();
        int closedPort;
        try (ServerSocket socket = new ServerSocket(0)) {
            closedPort = socket.getLocalPort();
        }
        try {
            int port = server.getAddress().getPort();
            create("probe-ready", "http", "http://127.0.0.1:" + port + READY_PATH);
            create("probe-auth", "http", "http://127.0.0.1:" + port + AUTH_PATH);
            create("probe-down", "http", "http://127.0.0.1:" + closedPort + "/mcp");
            create("probe-stdio", "stdio", "node fake-mcp.js");

            assertEquals("ready", probe("probe-ready"));
            assertEquals("credential_required", probe("probe-auth"));
            assertEquals("unreachable", probe("probe-down"));
            assertEquals("unreachable", probe("probe-stdio"));
        } finally {
            server.stop(0);
        }
    }

    // --- fixtures ---------------------------------------------------------------------------

    private void create(String name, String transport, String url) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("name", name);
        body.put("transport", transport);
        if ("stdio".equals(transport)) {
            body.put("command", "node");
            body.put("args", List.of("fake-mcp.js"));
        } else {
            body.put("url", url);
        }
        ResponseEntity<String> response = exchange(adminToken, HttpMethod.POST, REGISTRY, body);
        assertEquals(HttpStatus.CREATED, response.getStatusCode(), response.getBody());
    }

    private String probe(String name) {
        ResponseEntity<String> response = exchange(adminToken, HttpMethod.POST,
                REGISTRY + "/" + name + "/probe", null);
        assertEquals(HttpStatus.OK, response.getStatusCode(), response.getBody());
        return parse(response.getBody()).path("result").asText();
    }

    /** TestRestClient's default HttpURLConnection cannot send PATCH; the JDK client can. */
    private JdkResponse patch(String path, Map<String, Object> body) {
        try {
            java.net.http.HttpRequest request = java.net.http.HttpRequest.newBuilder(
                            java.net.URI.create(baseUrl + path))
                    .header("Authorization", "Bearer " + adminToken)
                    .header("Content-Type", "application/json")
                    .method("PATCH", java.net.http.HttpRequest.BodyPublishers.ofString(
                            objectMapper.writeValueAsString(body)))
                    .build();
            java.net.http.HttpResponse<String> response = java.net.http.HttpClient.newHttpClient()
                    .send(request, java.net.http.HttpResponse.BodyHandlers.ofString());
            return new JdkResponse(response.statusCode(), response.body());
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AssertionError(interrupted);
        } catch (Exception failure) {
            throw new AssertionError(failure);
        }
    }

    private HttpServer startStub() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(READY_PATH, exchange -> {
            byte[] request = exchange.getRequestBody().readAllBytes();
            assertTrue(new String(request, StandardCharsets.UTF_8).contains("initialize"));
            byte[] body = "{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{\"protocolVersion\":\"2025-06-18\"}}"
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.createContext(AUTH_PATH, exchange -> {
            exchange.getRequestBody().readAllBytes();
            byte[] body = "{\"error\":\"unauthorized\"}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(401, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        return server;
    }

    private UUID seedInstanceCredential(String label) {
        Credential created = credentialService.create(new CredentialService.CreateRequest(
                Credential.OWNER_INSTANCE, null, label, Credential.KIND_TOKEN, Credential.TIER_LEASE,
                new CredentialService.SecretPayload("probe-secret", null, null)), adminId.toString());
        return created.getId();
    }

    private void registerAdmin(String prefix) {
        adminId = registerUserViaHttp(prefix);
        GrantPreset adminRole = roleRepository.findByName(SystemGrantPresetCatalog.ADMIN).orElseThrow();
        GrantPresetBinding binding = new GrantPresetBinding(adminRole.getId(),
                AuthzContext.SUBJECT_USER, adminId, AccessScope.INSTANCE, null, adminId);
        bindingRepository.saveAndFlush(binding);
        authzContext.invalidate(adminId);
        assertTrue(authzContext.isInstanceAdmin(adminId), "fixture must really hold instance:admin");
        adminToken = tokens.get(adminId);
    }

    private String plainToken(String prefix) {
        UUID userId = registerUserViaHttp(prefix);
        return tokens.get(userId);
    }

    private final Map<UUID, String> tokens = new java.util.HashMap<>();

    private UUID registerUserViaHttp(String prefix) {
        String email = "instance-mcp-" + prefix + "-" + UUID.randomUUID() + "@test.com";
        ResponseEntity<AuthResponse> response = restClient.postForEntity(
                baseUrl + "/api/v1/auth/register",
                new RegisterRequest(email, TestDataFactory.PASSWORD, "Instance MCP API"),
                AuthResponse.class);
        assertEquals(HttpStatus.CREATED, response.getStatusCode(), String.valueOf(response.getBody()));
        User user = userRepository.findByEmail(email).orElseThrow();
        tokens.put(user.getId(), response.getBody().getAccessToken());
        return user.getId();
    }

    private ResponseEntity<String> exchange(String token, HttpMethod method, String path,
                                            Map<String, Object> body) {
        HttpHeaders headers = new HttpHeaders();
        if (token != null) {
            headers.setBearerAuth(token);
        }
        headers.setContentType(MediaType.APPLICATION_JSON);
        HttpEntity<?> entity = body == null ? new HttpEntity<>(headers) : new HttpEntity<>(body, headers);
        return restClient.exchange(baseUrl + path, method, entity, String.class);
    }

    private JsonNode parse(String json) {
        try {
            return objectMapper.readTree(json);
        } catch (tools.jackson.core.JacksonException e) {
            throw new AssertionError(e);
        }
    }

    private static String problemCode(ResponseEntity<String> response) {
        try {
            return new ObjectMapper().readTree(response.getBody()).path("code").asText("");
        } catch (tools.jackson.core.JacksonException e) {
            throw new AssertionError(e);
        }
    }

    private record JdkResponse(int status, String body) {}
}
