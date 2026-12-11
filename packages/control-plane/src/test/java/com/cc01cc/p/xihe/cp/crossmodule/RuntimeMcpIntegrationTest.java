package com.cc01cc.p.xihe.cp.crossmodule;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.containing;
import static com.github.tomakehurst.wiremock.client.WireMock.deleteRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.matching;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import com.cc01cc.p.xihe.cp.config.JwtTokenProvider;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.chat.repository.SessionRepository;
import com.cc01cc.p.xihe.cp.workspace.service.WorkspaceService;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.UUID;

/**
 * 逻辑 MCP 的**无会话**契约（PLAN-0308 M2 决策 #34）。
 *
 * <p>此前该测试断言的是「CP 签发/回传签名会话 id、按映射转发 mcp-session-id、
 * GET/DELETE 原样转发」——2026-07-28（SEP-2567）去会话化与本 PLAN 的实测根因
 * （Agent 侧 SDK 只能声明 2025-11-25 → 透传后 Runtime 走有会话/可恢复路径 →
 * 同一响应在 POST 与 GET 两通道各投递一次导致工具调用挂死）共同决定了新姿态：
 * 逻辑 MCP 固定按无会话世代服务，只谈 JSON，不签发会话，不提供 GET/DELETE。
 */
class RuntimeMcpIntegrationTest extends AbstractWireMockTest {

    @org.springframework.beans.factory.annotation.Autowired
    private com.cc01cc.p.xihe.cp.integration.WorkspaceFixture workspaceFixture;

    @Autowired
    private JwtTokenProvider jwtTokenProvider;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private SessionRepository sessionRepository;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private WorkspaceService workspaceService;
    @Autowired
    private com.cc01cc.p.xihe.cp.chat.repository.ChatRunRepository chatRuns;
    @Autowired
    private com.cc01cc.p.xihe.cp.auth.AgentRunTokenService runTokens;

    @DynamicPropertySource
    static void configureProperties(DynamicPropertyRegistry registry) {
        registry.add("cp.mcp.runtime-url", () -> "http://localhost:" + wireMock.port());
    }

    private static final String TOOLS_LIST_BODY = """
            {"jsonrpc":"2.0","method":"tools/list","id":1}
            """;
    private static final String INITIALIZE_BODY = """
            {"jsonrpc":"2.0","method":"initialize","params":{"protocolVersion":"2025-11-25"},"id":1}
            """;

    private String wsId;
    private String token;
    private String agentSessionId;

    private String agentLease(String sessionId, String principalId) {
        String userId = jwtTokenProvider.getUserIdFromToken(token);
        String runId = UUID.randomUUID().toString();
        chatRuns.saveAndFlush(new com.cc01cc.p.xihe.cp.chat.entity.ChatRun(
                runId, sessionId, userId, wsId, "runtime-mcp-" + runId, "runtime-mcp-hash",
                "provider", "model", "workspace", "running"));
        return runTokens.issue(UUID.fromString(runId), UUID.fromString(sessionId),
                UUID.fromString(wsId), principalId == null ? null : UUID.fromString(principalId),
                com.cc01cc.p.xihe.cp.auth.AgentRunTokenService.ISSUER_DISPATCH).token();
    }

    private String agentLease(String sessionId) {
        return agentLease(sessionId, null);
    }

    @BeforeEach
    void setUp() {
        super.setUp();
        token = registerAndLogin();
        String userId = jwtTokenProvider.getUserIdFromToken(token);
        // PLAN-0614: register no longer creates a workspace; the fixture creates the caller's own.
        wsId = workspaceFixture.createOwnedWorkspace("Mcp runtime workspace", userId).getId().toString();
        agentSessionId = UUID.randomUUID().toString();
        com.cc01cc.p.xihe.cp.chat.entity.Session session =
                new com.cc01cc.p.xihe.cp.chat.entity.Session(wsId, userId, "Agent MCP session");
        session.setId(UUID.fromString(agentSessionId));
        sessionRepository.saveAndFlush(session);
    }

    private HttpEntity<String> mcpEntity(String body) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setBearerAuth(token);
        headers.set("X-Workspace-Id", wsId);
        return new HttpEntity<>(body, headers);
    }

    /** Runtime 即使回传 mcp-session-id，CP 也不得再签发/回传给调用方（决策 #34）。 */
    private void initializeMcpWithoutSessions() {
        String runtimePath = "/internal/v1/runtime/workspaces/" + wsId + "/mcp";
        wireMock.stubFor(post(urlEqualTo(runtimePath))
                .withRequestBody(containing("\"method\":\"initialize\""))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withHeader("mcp-session-id", "runtime-session-" + UUID.randomUUID())
                        .withBody("{\"jsonrpc\":\"2.0\",\"result\":{\"protocolVersion\":\"2026-07-28\",\"capabilities\":{}},\"id\":1}")));

        ResponseEntity<String> response = restClient.postForEntity(
                url("/api/v1/mcp"), mcpEntity(INITIALIZE_BODY), String.class);
        assertEquals(HttpStatus.OK, response.getStatusCode());
        assertNull(response.getHeaders().getFirst("mcp-session-id"),
                "stateless logical MCP must not issue a protocol session id");
    }

    @Test
    void mcpToolsListForwardsToRuntime() {
        String runtimePath = "/internal/v1/runtime/workspaces/" + wsId + "/mcp";
        initializeMcpWithoutSessions();

        wireMock.stubFor(post(urlEqualTo(runtimePath))
                .withRequestBody(containing("\"method\":\"tools/list\""))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("{\"jsonrpc\":\"2.0\",\"result\":{\"tools\":["
                                + "{\"name\":\"apply_patch\",\"description\":\"Apply patch\","
                                + "\"inputSchema\":{\"type\":\"object\",\"properties\":{"
                                + "\"patches\":{\"type\":\"array\"}}}},"
                                + "{\"name\":\"write_file\"}]},\"id\":1}")));

        ResponseEntity<String> response = restClient.postForEntity(
                url("/api/v1/mcp"), mcpEntity(TOOLS_LIST_BODY), String.class);

        assertEquals(HttpStatus.OK, response.getStatusCode());
        assertTrue(response.getBody().contains("\"name\":\"apply_patch\""),
                "Gateway tools/list must carry the public apply_patch tool");
        assertTrue(response.getBody().contains("\"patches\":{\"type\":\"array\"}"),
                "apply_patch wire schema must remain structured");
        assertFalse(response.getBody().contains("revert_checkpoint"),
                "revert_checkpoint is a CP operation-record value, not a Gateway tool");

        wireMock.verify(postRequestedFor(urlEqualTo(runtimePath))
                .withHeader("Content-Type", containing("application/json"))
                .withRequestBody(containing("tools/list")));
    }

    @Test
    void userWorkspaceUiFileToolUsesUserGrantAndForwardsWithoutAgentSession() throws Exception {
        String runtimePath = "/internal/v1/runtime/workspaces/" + wsId + "/mcp";
        wireMock.stubFor(post(urlEqualTo(runtimePath))
                .withRequestBody(containing("\"method\":\"tools/list\""))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("{\"jsonrpc\":\"2.0\",\"result\":{\"tools\":["
                                + "{\"name\":\"list_directory\",\"inputSchema\":{\"type\":\"object\"}}"
                                + "]},\"id\":1}")));
        ResponseEntity<String> tools = restClient.postForEntity(
                url("/api/v1/mcp"), mcpEntity(TOOLS_LIST_BODY), String.class);
        assertEquals(HttpStatus.OK, tools.getStatusCode());
        assertTrue(tools.getBody().contains("list_directory"));

        String body = "{\"jsonrpc\":\"2.0\",\"method\":\"tools/call\","
                + "\"params\":{\"name\":\"list_directory\",\"arguments\":{\"path\":\"\"}},\"id\":31}";
        wireMock.stubFor(post(urlEqualTo(runtimePath))
                .withRequestBody(containing("\"name\":\"list_directory\""))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("{\"jsonrpc\":\"2.0\",\"result\":{\"content\":["
                                + "{\"type\":\"text\",\"text\":\"[]\"}]},\"id\":31}")));

        ResponseEntity<String> response = restClient.postForEntity(
                url("/api/v1/mcp"), mcpEntity(body), String.class);

        assertEquals(HttpStatus.OK, response.getStatusCode());
        assertTrue(response.getBody().contains("\"text\":\"[]\""), response.getBody());
        wireMock.verify(postRequestedFor(urlEqualTo(runtimePath))
                .withHeader("X-Runtime-Inbound-Token", equalTo("test-runtime-inbound-token"))
                .withRequestBody(containing("list_directory")));

        HttpHeaders forgedAgentContext = new HttpHeaders();
        forgedAgentContext.setContentType(MediaType.APPLICATION_JSON);
        forgedAgentContext.setBearerAuth(token);
        forgedAgentContext.set("X-Workspace-Id", wsId);
        forgedAgentContext.set("X-Chat-Run-Id", UUID.randomUUID().toString());
        forgedAgentContext.set("X-Tool-Call-Id", UUID.randomUUID().toString());
        ResponseEntity<String> forgedResponse = restClient.postForEntity(
                url("/api/v1/mcp"), new HttpEntity<>(body, forgedAgentContext), String.class);
        assertEquals(HttpStatus.FORBIDDEN, forgedResponse.getStatusCode());
        assertProblemRequestIdMatchesHeader(forgedResponse);
        wireMock.verify(1, postRequestedFor(urlEqualTo(runtimePath))
                .withRequestBody(containing("list_directory")));
    }

    @Test
    void userCannotInvokeAgentToolAndAgentCannotExecuteToolsWithoutSession() throws Exception {
        String runtimePath = "/internal/v1/runtime/workspaces/" + wsId + "/mcp";
        String userCall = "{\"jsonrpc\":\"2.0\",\"method\":\"tools/call\","
                + "\"params\":{\"name\":\"execute_command\",\"arguments\":{}},\"id\":41}";
        String requestId = "user-\"\\-0420";
        HttpHeaders userHeaders = new HttpHeaders();
        userHeaders.setContentType(MediaType.APPLICATION_JSON);
        userHeaders.setBearerAuth(token);
        userHeaders.set("X-Workspace-Id", wsId);
        userHeaders.set("X-Request-Id", requestId);
        ResponseEntity<String> userResponse = restClient.postForEntity(
                url("/api/v1/mcp"), new HttpEntity<>(userCall, userHeaders), String.class);

        assertEquals(HttpStatus.FORBIDDEN, userResponse.getStatusCode());
        assertProblemRequestIdMatchesHeader(userResponse);

        HttpHeaders serviceHeaders = new HttpHeaders();
        serviceHeaders.setContentType(MediaType.APPLICATION_JSON);
        serviceHeaders.set("x-xh-run-lease", agentLease(agentSessionId));
        serviceHeaders.set("X-Workspace-Id", wsId);
        String agentCall = "{\"jsonrpc\":\"2.0\",\"method\":\"tools/call\","
                + "\"params\":{\"name\":\"read_file\",\"arguments\":{\"path\":\"README.md\"}},\"id\":42}";
        ResponseEntity<String> agentResponse = restClient.postForEntity(
                url("/api/v1/mcp"), new HttpEntity<>(agentCall, serviceHeaders), String.class);

        // The run Lease pins a session, so the agent call reaches the controller; without a
        // body-declared application Session the budget gate fails closed with 400.
        assertEquals(HttpStatus.BAD_REQUEST, agentResponse.getStatusCode(),
                String.valueOf(agentResponse.getBody()));
        assertTrue(agentResponse.getBody().contains("MCP_BUDGET_SESSION_PATH_REQUIRED"),
                String.valueOf(agentResponse.getBody()));
        assertProblemRequestIdMatchesHeader(agentResponse);
        wireMock.verify(0, postRequestedFor(urlEqualTo(runtimePath)));
    }

    @Test
    void internalAgentCatalogOmitsMintingToolsAndUnknownCallsCreateNoRecords() throws Exception {
        String userId = jwtTokenProvider.getUserIdFromToken(token);
        String sessionId = UUID.randomUUID().toString();
        Session session = new Session(wsId, userId, "Agent minting tool surface");
        session.setId(UUID.fromString(sessionId));
        sessionRepository.saveAndFlush(session);

        String runtimePath = "/internal/v1/runtime/workspaces/" + wsId + "/mcp";
        wireMock.stubFor(post(urlEqualTo(runtimePath))
                .withRequestBody(containing("\"method\":\"tools/list\""))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("{\"jsonrpc\":\"2.0\",\"result\":{\"tools\":["
                                + "{\"name\":\"list_directory\"},{\"name\":\"read_file\"},"
                                + "{\"name\":\"write_file\"}]},\"id\":1}")));

        HttpHeaders agentHeaders = new HttpHeaders();
        agentHeaders.setContentType(MediaType.APPLICATION_JSON);
        agentHeaders.set("x-xh-run-lease", agentLease(sessionId));
        agentHeaders.set("X-Workspace-Id", wsId);
        agentHeaders.set("X-Session-Id", sessionId);
        ResponseEntity<String> toolList = restClient.postForEntity(
                url("/api/v1/mcp"), new HttpEntity<>(TOOLS_LIST_BODY, agentHeaders), String.class);

        assertEquals(HttpStatus.OK, toolList.getStatusCode());
        JsonNode tools = objectMapper.readTree(toolList.getBody()).path("result").path("tools");
        java.util.Set<String> names = new java.util.HashSet<>();
        tools.forEach(tool -> names.add(tool.path("name").asText()));
        assertTrue(names.contains("spawn_agent"), "the current CP-owned Agent tool remains available");
        assertTrue(names.contains("list_directory"), "the current Runtime tool list is forwarded");
        assertFalse(names.contains("CREATE_ACCOUNT"));
        assertFalse(names.contains("CREATE_TEMPLATE"));

        int principalsBefore = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM agent_principals", Integer.class);
        int templateConfigsBefore = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM config WHERE domain = 'agent-config'", Integer.class);
        int creationAuditsBefore = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM audit_logs WHERE action IN ('agent_principal_created', 'agent_template_created')",
                Integer.class);

        for (String unavailableTool : java.util.List.of("CREATE_ACCOUNT", "CREATE_TEMPLATE")) {
            String callBody = "{\"jsonrpc\":\"2.0\",\"method\":\"tools/call\",\"id\":7,"
                    + "\"params\":{\"name\":\"" + unavailableTool + "\",\"arguments\":{}}}";
            ResponseEntity<String> denied = restClient.postForEntity(
                    url("/api/v1/mcp"), new HttpEntity<>(callBody, agentHeaders), String.class);
            assertEquals(HttpStatus.BAD_REQUEST, denied.getStatusCode(), unavailableTool);
            assertEquals("UNKNOWN_TOOL", objectMapper.readTree(denied.getBody()).path("code").asText());
        }

        assertEquals(principalsBefore, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM agent_principals", Integer.class));
        assertEquals(templateConfigsBefore, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM config WHERE domain = 'agent-config'", Integer.class));
        assertEquals(creationAuditsBefore, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM audit_logs WHERE action IN ('agent_principal_created', 'agent_template_created')",
                Integer.class));
        wireMock.verify(0, postRequestedFor(urlEqualTo(runtimePath))
                .withRequestBody(containing("\"name\":\"CREATE_ACCOUNT\"")));
        wireMock.verify(0, postRequestedFor(urlEqualTo(runtimePath))
                .withRequestBody(containing("\"name\":\"CREATE_TEMPLATE\"")));
    }

    @Test
    void malformedAgentSessionIdIsRejectedAsNotFoundBeforeRuntimeDispatch() throws Exception {
        String runtimePath = "/internal/v1/runtime/workspaces/" + wsId + "/mcp";
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("x-xh-run-lease", agentLease(agentSessionId));
        headers.set("X-Workspace-Id", wsId);
        headers.set("X-Session-Id", "not-a-uuid");
        String body = "{\"jsonrpc\":\"2.0\",\"method\":\"tools/call\","
                + "\"params\":{\"name\":\"read_file\",\"arguments\":{\"path\":\"README.md\"}},\"id\":43}";

        ResponseEntity<String> response = restClient.postForEntity(
                url("/api/v1/mcp"), new HttpEntity<>(body, headers), String.class);

        // A declared session outside the Lease's pinned run is a scope contradiction. The
        // malformed value therefore fails at the Lease gate, not after a Runtime dispatch.
        assertEquals(HttpStatus.FORBIDDEN, response.getStatusCode());
        assertEquals("RUN_LEASE_SCOPE_DENIED",
                objectMapper.readTree(response.getBody()).path("code").asText());
        wireMock.verify(0, postRequestedFor(urlEqualTo(runtimePath)));
    }

    private void assertProblemRequestIdMatchesHeader(ResponseEntity<String> response) throws Exception {
        String requestId = response.getHeaders().getFirst("X-Request-Id");
        assertNotNull(requestId);
        JsonNode problem = objectMapper.readTree(response.getBody());
        assertEquals(requestId, problem.path("requestId").asText(),
                "Problem Details requestId must match its response header");
    }

    /**
     * 客户端声明旧版本 + SSE Accept 时：CP 仍按**固定版本**转发（上游必须收到规范的
     * 双 Accept——rmcp 对只声明 JSON 的请求回 406），但不再转发会话与可恢复相关头。
     */
    @Test
    void mcpForwardPinsStatelessProtocolVersionAndDropsSessionHeaders() {
        String runtimePath = "/internal/v1/runtime/workspaces/" + wsId + "/mcp";
        wireMock.stubFor(post(urlEqualTo(runtimePath))
                .withRequestBody(containing("\"method\":\"tools/list\""))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("{\"jsonrpc\":\"2.0\",\"result\":{\"tools\":[]},\"id\":1}")));

        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setBearerAuth(token);
        headers.set("X-Workspace-Id", wsId);
        headers.set("MCP-Protocol-Version", "2025-11-25");
        headers.set("Accept", "application/json, text/event-stream");
        headers.set("Last-Event-ID", "evt-1");

        ResponseEntity<String> response = restClient.postForEntity(
                url("/api/v1/mcp"), new HttpEntity<>(TOOLS_LIST_BODY, headers), String.class);
        assertEquals(HttpStatus.OK, response.getStatusCode());

        wireMock.verify(postRequestedFor(urlEqualTo(runtimePath))
                .withHeader("Accept", equalTo("application/json, text/event-stream"))
                .withHeader("MCP-Protocol-Version", equalTo("2026-07-28")));
        wireMock.verify(0, postRequestedFor(urlEqualTo(runtimePath))
                .withHeader("mcp-session-id", matching(".+")));
        wireMock.verify(0, postRequestedFor(urlEqualTo(runtimePath))
                .withHeader("Last-Event-ID", matching(".+")));
    }

    /**
     * 决策 #34②：Runtime 以 SSE 帧应答时，CP 在下游解包为纯 JSON
     * （调用方不接触 SSE 帧、Last-Event-ID 与事件重放语义）。
     */
    @Test
    void mcpForwardUnwrapsSseResponseToJson() {
        String runtimePath = "/internal/v1/runtime/workspaces/" + wsId + "/mcp";
        wireMock.stubFor(post(urlEqualTo(runtimePath))
                .withRequestBody(containing("\"method\":\"tools/list\""))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "text/event-stream")
                        .withBody("event: message\ndata: {\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{\"tools\":[]}}\n\n")));

        ResponseEntity<String> response = restClient.postForEntity(
                url("/api/v1/mcp"), mcpEntity(TOOLS_LIST_BODY), String.class);

        assertEquals(HttpStatus.OK, response.getStatusCode());
        assertEquals(MediaType.APPLICATION_JSON_VALUE, response.getHeaders().getFirst("Content-Type"));
        // 合并响应回显调用方 id（id=1），并携带 2026-07-28 modern 结果必填字段。
        assertEquals(
                "{\"jsonrpc\":\"2.0\",\"result\":{\"tools\":[],\"catalog\":{\"kind\":\"tool_catalog\","
                        + "\"total\":0,\"eager\":0,\"deferred\":0,\"alwaysLoad\":0,\"allTokens\":0,"
                        + "\"declaredTokens\":0},\"resultType\":\"complete\",\"cacheScope\":\"private\","
                        + "\"ttlMs\":0},\"id\":1}",
                response.getBody(),
                "SSE framing must be unwrapped before returning to the caller");
        assertNull(response.getHeaders().getFirst("mcp-session-id"));
    }

    @Test
    void mcpReturns400WhenMissingWorkspaceId() {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setBearerAuth(jwtTokenProvider.createAccessToken(
                "no-workspace-user", "no-workspace@test.com", "USER", null, 0));
        HttpEntity<String> entity = new HttpEntity<>(TOOLS_LIST_BODY, headers);

        ResponseEntity<String> response = restClient.postForEntity(
                url("/api/v1/mcp"), entity, String.class);

        assertEquals(HttpStatus.UNAUTHORIZED, response.getStatusCode());
    }

    @Test
    // PLAN-0557/BL-109: a failed system catalog is not a partial success. The logical
    // MCP surface fails closed instead of silently dropping every system tool.
    void mcpToolsListFailsClosedWhenRuntimeErrors() {
        String runtimePath = "/internal/v1/runtime/workspaces/" + wsId + "/mcp";
        initializeMcpWithoutSessions();
        wireMock.stubFor(post(urlEqualTo(runtimePath))
                .withRequestBody(containing("\"method\":\"tools/list\""))
                .willReturn(aResponse().withStatus(500)));

        org.springframework.web.client.HttpServerErrorException error =
                org.junit.jupiter.api.Assertions.assertThrows(
                        org.springframework.web.client.HttpServerErrorException.class,
                        () -> restClient.postForEntity(
                                url("/api/v1/mcp"), mcpEntity(TOOLS_LIST_BODY), String.class));

        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, error.getStatusCode());
        String body = error.getResponseBodyAsString();
        assertTrue(body.contains("\"code\":\"RUNTIME_UNAVAILABLE\""));
        assertTrue(body.contains("\"reason\":\"upstream_error\""));
        assertFalse(body.contains("UNKNOWN_TOOL"));

        wireMock.verify(postRequestedFor(urlEqualTo(runtimePath))
                .withRequestBody(containing("\"method\":\"tools/list\"")));
    }

    /** 决策 #34：无会话 ⇒ 不提供服务端主动推送通道（不再转发 GET）。 */
    @Test
    void mcpGetIsRejectedWithoutForwarding() {
        String runtimePath = "/internal/v1/runtime/workspaces/" + wsId + "/mcp";
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(token);
        headers.set("X-Workspace-Id", wsId);

        ResponseEntity<String> response = restClient.exchange(
                url("/api/v1/mcp"), HttpMethod.GET, new HttpEntity<>(headers), String.class);

        assertEquals(HttpStatus.METHOD_NOT_ALLOWED, response.getStatusCode());
        assertTrue(response.getBody().contains("MCP_STREAM_NOT_SUPPORTED"));
        wireMock.verify(0, getRequestedFor(urlEqualTo(runtimePath)));
    }

    /** 决策 #34：无会话 ⇒ 没有可终止的协议会话（不再转发 DELETE）。 */
    @Test
    void mcpDeleteIsRejectedWithoutForwarding() {
        String runtimePath = "/internal/v1/runtime/workspaces/" + wsId + "/mcp";
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(token);
        headers.set("X-Workspace-Id", wsId);

        ResponseEntity<String> response = restClient.exchange(
                url("/api/v1/mcp"), HttpMethod.DELETE, new HttpEntity<>(headers), String.class);

        assertEquals(HttpStatus.METHOD_NOT_ALLOWED, response.getStatusCode());
        assertTrue(response.getBody().contains("MCP_SESSION_NOT_SUPPORTED"));
        wireMock.verify(0, deleteRequestedFor(urlEqualTo(runtimePath)));
    }

    @Test
    void mcpServicePrincipalAuthorizesWorkspaceWithoutTenantUser() {
        String runtimePath = "/internal/v1/runtime/workspaces/" + wsId + "/mcp";
        wireMock.stubFor(post(urlEqualTo(runtimePath))
                .withRequestBody(containing("\"method\":\"initialize\""))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withHeader("mcp-session-id", "service-runtime-session")
                        .withBody("{\"jsonrpc\":\"2.0\",\"result\":{},\"id\":1}")));

        String ownerPrincipal = jwtTokenProvider.getUserIdFromToken(token);
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("x-xh-run-lease", agentLease(agentSessionId, ownerPrincipal));
        headers.set("X-Workspace-Id", wsId);
        headers.set("X-Session-Id", agentSessionId);
        ResponseEntity<String> response = restClient.postForEntity(
                url("/api/v1/mcp"), new HttpEntity<>(INITIALIZE_BODY, headers), String.class);

        assertEquals(HttpStatus.OK, response.getStatusCode());
        assertNull(response.getHeaders().getFirst("mcp-session-id"));
        wireMock.verify(postRequestedFor(urlEqualTo(runtimePath))
                .withHeader("X-Runtime-Inbound-Token", equalTo("test-runtime-inbound-token")));

        wireMock.stubFor(post(urlEqualTo(runtimePath))
                .withRequestBody(containing("\"method\":\"tools/list\""))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("{\"jsonrpc\":\"2.0\",\"result\":{\"tools\":[]},\"id\":1}")));
        HttpHeaders followUpHeaders = new HttpHeaders();
        followUpHeaders.setContentType(MediaType.APPLICATION_JSON);
        followUpHeaders.set("x-xh-run-lease", agentLease(agentSessionId, ownerPrincipal));
        followUpHeaders.set("X-Workspace-Id", wsId);
        followUpHeaders.set("X-Session-Id", agentSessionId);
        ResponseEntity<String> followUp = restClient.postForEntity(
                url("/api/v1/mcp"), new HttpEntity<>(TOOLS_LIST_BODY, followUpHeaders), String.class);
        assertEquals(HttpStatus.OK, followUp.getStatusCode());
    }

    @Test
    void mcpRejectsWorkspaceHeaderThatDiffersFromAuthenticatedToken() {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setBearerAuth(token);
        headers.set("X-Workspace-Id", java.util.UUID.randomUUID().toString());

        ResponseEntity<String> response = restClient.postForEntity(
                url("/api/v1/mcp"), new HttpEntity<>(INITIALIZE_BODY, headers), String.class);

        assertEquals(HttpStatus.FORBIDDEN, response.getStatusCode());
    }

    /**
     * PLAN-0537: the logical MCP is stateless, so any inbound {@code mcp-session-id}
     * is a protocol error and fails closed without needing a signing key.
     */
    @Test
    void mcpRejectsAnySessionId() {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setBearerAuth(token);
        headers.set("X-Workspace-Id", wsId);
        headers.set("mcp-session-id", "not-a-signed-session");

        ResponseEntity<String> response = restClient.postForEntity(
                url("/api/v1/mcp"), new HttpEntity<>(TOOLS_LIST_BODY, headers), String.class);

        assertEquals(HttpStatus.FORBIDDEN, response.getStatusCode());
        assertTrue(response.getBody().contains("MCP_SESSION_INVALID"));
    }

    /** PLAN-0537: authorize() runs before the 405, so a session header yields 403 first. */
    @Test
    void mcpDeleteWithSessionIdIsForbiddenBeforeThe405() {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(token);
        headers.set("X-Workspace-Id", wsId);
        headers.set("mcp-session-id", "any-session");

        ResponseEntity<String> response = restClient.exchange(
                url("/api/v1/mcp"), HttpMethod.DELETE, new HttpEntity<>(headers), String.class);

        assertEquals(HttpStatus.FORBIDDEN, response.getStatusCode());
        assertTrue(response.getBody().contains("MCP_SESSION_INVALID"));
    }
}
