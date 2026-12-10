package com.cc01cc.p.xihe.cp.mcp;

import com.cc01cc.p.xihe.cp.AbstractReusableIntegrationTest;
import com.cc01cc.p.xihe.cp.auth.AuthResponse;
import com.cc01cc.p.xihe.cp.auth.RegisterRequest;
import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
import com.cc01cc.p.xihe.cp.policy.entity.GrantPreset;
import com.cc01cc.p.xihe.cp.policy.entity.GrantPresetBinding;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.workspace.entity.Workspace;
import com.cc01cc.p.xihe.cp.integration.TestDataFactory;
import com.cc01cc.p.xihe.cp.integration.WorkspaceFixture;
import com.cc01cc.p.xihe.cp.policy.AccessScope;
import com.cc01cc.p.xihe.cp.policy.AuthzContext;
import com.cc01cc.p.xihe.cp.policy.SystemGrantPresetCatalog;
import com.cc01cc.p.xihe.cp.chat.repository.ChatRunRepository;
import com.cc01cc.p.xihe.cp.policy.repository.GrantPresetBindingRepository;
import com.cc01cc.p.xihe.cp.policy.repository.GrantPresetRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionRepository;
import com.cc01cc.p.xihe.cp.auth.repository.UserRepository;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * task-1866: the budget-caps snapshot face over real HTTP. The instance layer has no scopeId
 * (there is no row id to send), while workspace/session/run keep the UUID address. Every case
 * pins status and code, so a random failure cannot masquerade as the contract rule.
 */
class McpBudgetCapSnapshotIntegrationTest extends AbstractReusableIntegrationTest {

    private static final String SNAPSHOT = "/api/v1/instance/mcp/budget-caps/snapshot";
    private static final String CAPS = "/api/v1/instance/mcp/budget-caps";

    @Autowired private UserRepository userRepository;
    @Autowired private WorkspaceRepository workspaceRepository;
    @Autowired private SessionRepository sessionRepository;
    @Autowired private ChatRunRepository chatRunRepository;
    @Autowired private GrantPresetRepository roleRepository;
    @Autowired private GrantPresetBindingRepository bindingRepository;
    @Autowired private WorkspaceFixture workspaceFixture;
    @Autowired private AuthzContext authzContext;
    @Autowired private ObjectMapper objectMapper;

    @Test
    void instanceSnapshotIsReachableWithoutScopeIdAndReturnsEffectiveUsedRemaining()
            throws Exception {
        Actor admin = admin("instance");
        String server = seedServer(admin, "task-1866-instance");
        putInstanceCap(admin.token(), server, 10L, 2_000L);

        ResponseEntity<String> snapshot = exchange(admin.token(), HttpMethod.GET,
                SNAPSHOT + "?scopeKind=instance&serverName=" + server, null);
        assertEquals(HttpStatus.OK, snapshot.getStatusCode(), snapshot.getBody());
        JsonNode body = parse(snapshot.getBody());
        assertEquals(server, body.path("serverName").asText());
        assertEquals(1, body.path("layers").size(), body.toString());
        JsonNode layer = body.path("layers").get(0);
        assertEquals("instance", layer.path("kind").asText());
        assertEquals(10L, layer.path("calls").path("effective").asLong());
        assertEquals(0L, layer.path("calls").path("used").asLong());
        assertEquals(10L, layer.path("calls").path("remaining").asLong());
        assertEquals("instance", layer.path("calls").path("sourceLayer").asText());
        assertEquals(2_000L, layer.path("bytes").path("effective").asLong());

        ResponseEntity<String> withScope = exchange(admin.token(), HttpMethod.GET,
                SNAPSHOT + "?scopeKind=instance&serverName=" + server
                        + "&scopeId=" + UUID.randomUUID(), null);
        assertEquals(HttpStatus.BAD_REQUEST, withScope.getStatusCode(), withScope.getBody());
        assertEquals("INVALID_REQUEST", problemCode(withScope));
    }

    @Test
    void workspaceAndSessionSnapshotsKeepTheirUuidAddress() throws Exception {
        Actor owner = user("owner");
        Actor admin = admin("shape");
        Workspace workspace = workspaceFixture.createOwnedWorkspace("task-1866 workspace",
                owner.id().toString());
        String server = seedServer(admin, "task-1866-workspace");
        putInstanceCap(admin.token(), server, 10L, 2_000L);
        putWorkspaceCap(owner.token(), workspace.getId(), server, 7L, 1_000L);

        ResponseEntity<String> workspaceSnapshot = exchange(owner.token(), HttpMethod.GET,
                SNAPSHOT + "?scopeKind=workspace&scopeId=" + workspace.getId()
                        + "&serverName=" + server, null);
        assertEquals(HttpStatus.OK, workspaceSnapshot.getStatusCode(), workspaceSnapshot.getBody());
        JsonNode workspaceBody = parse(workspaceSnapshot.getBody());
        assertEquals(2, workspaceBody.path("layers").size(), workspaceBody.toString());
        JsonNode workspaceLayer = workspaceBody.path("layers").get(1);
        assertEquals("workspace", workspaceLayer.path("kind").asText());
        assertEquals(7L, workspaceLayer.path("calls").path("effective").asLong());

        Session session = new Session(workspace.getId().toString(), owner.id().toString(),
                "task-1866 session");
        session.setId(UUID.randomUUID());
        session.setConfigSnapshot(objectMapper.createObjectNode());
        sessionRepository.saveAndFlush(session);
        putSessionCap(owner.token(), session.getId(), server, 3L, 400L);

        ResponseEntity<String> sessionSnapshot = exchange(owner.token(), HttpMethod.GET,
                SNAPSHOT + "?scopeKind=session&scopeId=" + session.getId()
                        + "&serverName=" + server, null);
        assertEquals(HttpStatus.OK, sessionSnapshot.getStatusCode(), sessionSnapshot.getBody());
        JsonNode sessionBody = parse(sessionSnapshot.getBody());
        assertEquals(3, sessionBody.path("layers").size(), sessionBody.toString());
        JsonNode sessionLayer = sessionBody.path("layers").get(2);
        assertEquals("session", sessionLayer.path("kind").asText());
        assertEquals(3L, sessionLayer.path("calls").path("effective").asLong());
        assertEquals(400L, sessionLayer.path("bytes").path("effective").asLong());

        UUID runId = UUID.randomUUID();
        chatRunRepository.saveAndFlush(new ChatRun(runId.toString(), session.getId().toString(),
                owner.id().toString(), workspace.getId().toString(), "task-1866-run", "hash",
                "provider", "model", "workspace", "running"));
        ResponseEntity<String> runSnapshot = exchange(owner.token(), HttpMethod.GET,
                SNAPSHOT + "?scopeKind=run&scopeId=" + runId + "&serverName=" + server, null);
        assertEquals(HttpStatus.OK, runSnapshot.getStatusCode(), runSnapshot.getBody());
        JsonNode runBody = parse(runSnapshot.getBody());
        assertEquals(4, runBody.path("layers").size(), runBody.toString());
        assertEquals("run", runBody.path("layers").get(3).path("kind").asText());
        assertEquals(3L, runBody.path("layers").get(3).path("calls").path("effective").asLong());

        ResponseEntity<String> runWrite = exchange(owner.token(), HttpMethod.PUT, CAPS,
                capBody("run", runId, server, 1L, 100L));
        assertEquals(HttpStatus.FORBIDDEN, runWrite.getStatusCode(), runWrite.getBody());
        assertEquals("MCP_BUDGET_RUN_LAYER_READ_ONLY", problemCode(runWrite));
    }

    @Test
    void childCapAboveParentIsRefusedAndAdminGateIsEnforced() throws Exception {
        Actor admin = admin("gate");
        Actor owner = user("owner");
        Workspace workspace = workspaceFixture.createOwnedWorkspace("task-1866 parent",
                owner.id().toString());
        String server = seedServer(admin, "task-1866-parent");
        putInstanceCap(admin.token(), server, 5L, 500L);

        ResponseEntity<String> nonAdminInstance = exchange(owner.token(), HttpMethod.GET,
                SNAPSHOT + "?scopeKind=instance&serverName=" + server, null);
        assertEquals(HttpStatus.FORBIDDEN, nonAdminInstance.getStatusCode(),
                nonAdminInstance.getBody());
        assertEquals("FORBIDDEN", problemCode(nonAdminInstance));

        ResponseEntity<String> above = exchange(owner.token(), HttpMethod.PUT, CAPS,
                capBody("workspace", workspace.getId(), server, 6L, 500L));
        assertEquals(HttpStatus.CONFLICT, above.getStatusCode(), above.getBody());
        assertEquals("MCP_BUDGET_CAP_ABOVE_PARENT", problemCode(above));

        ResponseEntity<String> tokens = exchange(admin.token(), HttpMethod.PUT, CAPS,
                capBodyWithTokens("instance", null, server, 5L, 1_000L));
        assertEquals(HttpStatus.BAD_REQUEST, tokens.getStatusCode(), tokens.getBody());
        assertEquals("MCP_BUDGET_TOKENS_UNSUPPORTED", problemCode(tokens));
    }

    private String seedServer(Actor admin, String prefix) {
        String name = prefix + "-" + UUID.randomUUID();
        java.util.Map<String, Object> body = new java.util.LinkedHashMap<>();
        body.put("name", name);
        body.put("transport", "http");
        body.put("url", "http://127.0.0.1:1/mcp");
        ResponseEntity<String> response = exchange(admin.token(), HttpMethod.POST,
                "/api/v1/instance/mcp", body);
        assertEquals(HttpStatus.CREATED, response.getStatusCode(), response.getBody());
        return name;
    }

    private void putInstanceCap(String token, String server, Long maxCalls, Long maxBytes) {
        ResponseEntity<String> response = exchange(token, HttpMethod.PUT, CAPS,
                capBody("instance", null, server, maxCalls, maxBytes));
        assertEquals(HttpStatus.OK, response.getStatusCode(), response.getBody());
    }

    private void putWorkspaceCap(String token, UUID workspaceId, String server, Long maxCalls,
                                 Long maxBytes) {
        ResponseEntity<String> response = exchange(token, HttpMethod.PUT, CAPS,
                capBody("workspace", workspaceId, server, maxCalls, maxBytes));
        assertEquals(HttpStatus.OK, response.getStatusCode(), response.getBody());
    }

    private void putSessionCap(String token, UUID sessionId, String server, Long maxCalls,
                               Long maxBytes) {
        ResponseEntity<String> response = exchange(token, HttpMethod.PUT, CAPS,
                capBody("session", sessionId, server, maxCalls, maxBytes));
        assertEquals(HttpStatus.OK, response.getStatusCode(), response.getBody());
    }

    private java.util.Map<String, Object> capBody(String kind, UUID scopeId, String server,
                                                  Long maxCalls, Long maxBytes) {
        java.util.Map<String, Object> body = new java.util.LinkedHashMap<>();
        body.put("scopeKind", kind);
        if (scopeId != null) {
            body.put("scopeId", scopeId.toString());
        }
        body.put("serverName", server);
        body.put("maxCalls", maxCalls);
        body.put("maxBytes", maxBytes);
        body.put("softPct", 80);
        if ("instance".equals(kind)) {
            body.put("period", "month");
            body.put("depthLimit", 3);
            body.put("runFanoutLimit", 8);
        }
        return body;
    }

    private java.util.Map<String, Object> capBodyWithTokens(String kind, UUID scopeId,
                                                            String server, Long maxCalls,
                                                            Long maxBytes) {
        java.util.Map<String, Object> body = capBody(kind, scopeId, server, maxCalls, maxBytes);
        body.put("maxTokens", 1L);
        return body;
    }

    private Actor admin(String label) throws Exception {
        Actor actor = user("admin-" + label);
        GrantPreset adminRole = roleRepository.findByName(SystemGrantPresetCatalog.ADMIN)
                .orElseThrow();
        GrantPresetBinding binding = new GrantPresetBinding(adminRole.getId(),
                AuthzContext.SUBJECT_USER, actor.id(), AccessScope.INSTANCE, null, actor.id());
        bindingRepository.saveAndFlush(binding);
        authzContext.invalidate(actor.id());
        assertTrue(authzContext.isInstanceAdmin(actor.id()), "fixture must hold instance:admin");
        return actor;
    }

    private Actor user(String label) throws Exception {
        String email = "task-1866-" + label + "-" + UUID.randomUUID() + "@test.com";
        ResponseEntity<AuthResponse> response = restClient.postForEntity(
                baseUrl + "/api/v1/auth/register",
                new RegisterRequest(email, TestDataFactory.PASSWORD, "Task 1866 API"),
                AuthResponse.class);
        assertEquals(HttpStatus.CREATED, response.getStatusCode(),
                String.valueOf(response.getBody()));
        User user = userRepository.findByEmail(email).orElseThrow();
        return new Actor(user.getId(), response.getBody().getAccessToken());
    }

    private ResponseEntity<String> exchange(String token, HttpMethod method, String path,
                                            java.util.Map<String, Object> body) {
        HttpHeaders headers = new HttpHeaders();
        if (token != null) {
            headers.setBearerAuth(token);
        }
        headers.setContentType(MediaType.APPLICATION_JSON);
        HttpEntity<?> entity = body == null
                ? new HttpEntity<>(headers) : new HttpEntity<>(body, headers);
        return restClient.exchange(baseUrl + path, method, entity, String.class);
    }

    private JsonNode parse(String json) {
        try {
            return objectMapper.readTree(json);
        } catch (tools.jackson.core.JacksonException cause) {
            throw new AssertionError(cause);
        }
    }

    private static String problemCode(ResponseEntity<String> response) {
        try {
            return new ObjectMapper().readTree(response.getBody()).path("code").asText("");
        } catch (tools.jackson.core.JacksonException cause) {
            throw new AssertionError(cause);
        }
    }

    private record Actor(UUID id, String token) {
    }
}
