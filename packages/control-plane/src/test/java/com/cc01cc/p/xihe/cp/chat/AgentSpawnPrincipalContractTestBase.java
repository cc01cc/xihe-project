package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.support.TestAgentPrincipals;
import com.cc01cc.p.xihe.cp.integration.TestDataFactory;
import com.cc01cc.p.xihe.cp.integration.WorkspaceFixture;
import com.cc01cc.p.xihe.cp.AbstractIntegrationTest;
import com.cc01cc.p.xihe.cp.principal.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.policy.entity.AuthorizationGrant;
import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.workspace.entity.Workspace;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceAgent;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceAgentId;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceRole;
import com.cc01cc.p.xihe.cp.mcp.McpProxyController;
import com.cc01cc.p.xihe.cp.principal.repository.AgentPrincipalRepository;
import com.cc01cc.p.xihe.cp.policy.repository.AuthorizationGrantRepository;
import com.cc01cc.p.xihe.cp.chat.repository.ChatApprovalRepository;
import com.cc01cc.p.xihe.cp.chat.repository.ChatRunRepository;
import com.cc01cc.p.xihe.cp.chat.repository.MessageRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionParticipantRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionRepository;
import com.cc01cc.p.xihe.cp.auth.repository.UserRepository;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceAgentRepository;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceRepository;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceRootRepository;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.cc01cc.p.xihe.cp.support.TestWorkspaceCleanup;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static com.github.tomakehurst.wiremock.client.WireMock.containing;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;

abstract class AgentSpawnPrincipalContractTestBase extends AbstractIntegrationTest {
    static final String RUN_LEASE_HEADER = "x-xh-run-lease";

    @Autowired
    com.cc01cc.p.xihe.cp.config.ConfigService configService;

    @Autowired
    ChatRunRepository chatRunRepository;

    @Autowired
    SessionRepository sessionRepository;

    @Autowired
    SessionParticipantRepository sessionParticipantRepository;

    @Autowired
    com.cc01cc.p.xihe.cp.provider.repository.ProviderConnectionRepository providerConnectionRepository;

    @Autowired
    com.cc01cc.p.xihe.cp.provider.service.ApiRequestTemplateService apiRequestTemplates;

    @Autowired
    com.cc01cc.p.xihe.cp.chat.service.SessionGrantService sessionGrants;

    @Autowired
    MessageRepository messageRepository;

    @Autowired
    WorkspaceRepository workspaceRepository;

    @Autowired
    WorkspaceRootRepository workspaceRootRepository;

    @Autowired
    WorkspaceFixture workspaceFixture;

    @Autowired
    UserRepository userRepository;

    @Autowired
    AgentPrincipalRepository agentPrincipalRepository;

    @Autowired
    WorkspaceAgentRepository workspaceAgentRepository;

    @Autowired
    AuthorizationGrantRepository grantRepository;

    @Autowired
    ApprovalService approvalService;

    @Autowired
    AgentSpawnExecutionService executionService;

    @Autowired
    ChatApprovalRepository chatApprovalRepository;

    @Autowired
    McpProxyController mcpProxyController;

    @Autowired
    com.cc01cc.p.xihe.cp.mcp.repository.McpInvocationRepository mcpInvocationRepository;

    @Autowired
    PlatformTransactionManager transactionManager;

    @Autowired
    com.cc01cc.p.xihe.cp.auth.AgentRunTokenService runTokens;

    @MockitoSpyBean
    ChatController chatController;

    @MockitoBean
    ApprovalAgentClient approvalAgentClient;

    @Autowired
    ObjectMapper objectMapper;

    @Autowired
    JdbcTemplate jdbcTemplate;

    String userId;

    String workspaceId;

    UUID principalId;

    final java.util.List<String> fixtureRunIds = new java.util.ArrayList<>();

    final List<UUID> restrictedPrincipalIds = new java.util.ArrayList<>();

    final List<UUID> additionalWorkspaceIds = new java.util.ArrayList<>();

    @AfterEach
    void cleanFixtures() {
        for (UUID additionalWorkspaceId : additionalWorkspaceIds) {
            TestWorkspaceCleanup.deleteWorkspaceData(jdbcTemplate, additionalWorkspaceId.toString());
        }
        if (workspaceId != null) {
            SpawnTestSupport.clearForWorkspace(mcpInvocationRepository, jdbcTemplate, workspaceId, fixtureRunIds);
            fixtureRunIds.clear();
            TestWorkspaceCleanup.deleteWorkspaceData(jdbcTemplate, workspaceId);
        }
        if (principalId != null && workspaceId != null
                && workspaceAgentRepository.existsById(
                        new WorkspaceAgentId(principalId, UUID.fromString(workspaceId)))) {
            workspaceAgentRepository.deleteById(new WorkspaceAgentId(principalId, UUID.fromString(workspaceId)));
        }
        if (principalId != null) {
            grantRepository.deleteAll(grantRepository.findBySubjectTypeAndSubjectId(
                    "agent_principal", principalId));
            agentPrincipalRepository.deleteById(principalId);
        }
        for (UUID restrictedPrincipalId : restrictedPrincipalIds) {
            WorkspaceAgentId bindingId = new WorkspaceAgentId(restrictedPrincipalId, UUID.fromString(workspaceId));
            if (workspaceAgentRepository.existsById(bindingId)) {
                workspaceAgentRepository.deleteById(bindingId);
            }
            agentPrincipalRepository.deleteById(restrictedPrincipalId);
        }
        restrictedPrincipalIds.clear();
        for (UUID additionalWorkspaceId : additionalWorkspaceIds) {
            TestWorkspaceCleanup.deleteWorkspace(jdbcTemplate, additionalWorkspaceId);
        }
        additionalWorkspaceIds.clear();
        if (workspaceId != null) {
            TestWorkspaceCleanup.deleteWorkspace(jdbcTemplate, UUID.fromString(workspaceId));
        }
        if (userId != null) {
            userRepository.deleteById(UUID.fromString(userId));
        }
    }

    @BeforeEach
    void readErrorResponsesInsteadOfThrowing() {
        restClient.setFailOnServerErrorsOnly();
    }

    record ParentFixture(String parentSessionId, String parentRunId,
                                 String toolCallId, UUID invocationId, String lease) {}

    ParentFixture restrictedFixture(String toolName, String argumentsPreview) {
        ensureWorkspace();
        AgentPrincipal restricted = TestAgentPrincipals.newUserAgentPrincipal(UUID.fromString(userId));
        restricted.setName("Restricted principal " + UUID.randomUUID().toString().substring(0, 8));
        restricted.setCreatedByUserId(userId);
        restricted.setAgentOwnerUserId(UUID.fromString(userId));
        var snapshot = objectMapper.createObjectNode();
        snapshot.set("permissions", objectMapper.createArrayNode());
        restricted.setTemplateSnapshot(snapshot);
        restricted = agentPrincipalRepository.saveAndFlush(restricted);
        restrictedPrincipalIds.add(restricted.getId());
        workspaceAgentRepository.saveAndFlush(new WorkspaceAgent(restricted.getId().toString(), workspaceId,
                objectMapper.createArrayNode()));
        Session parentSession = new Session(workspaceId, userId,
                "Restricted parent " + UUID.randomUUID().toString().substring(0, 8));
        parentSession.setId(UUID.randomUUID());
        parentSession.setApprovalMode("auto");
        ChatBindingTestSupport.bindNewChatConnection(parentSession, providerConnectionRepository, apiRequestTemplates, userId);
        sessionRepository.saveAndFlush(parentSession);
        String parentRunId = UUID.randomUUID().toString();
        ChatRun restrictedParentRun = new ChatRun(
                parentRunId, parentSession.getId().toString(), userId, workspaceId,
                "restricted-parent-" + parentRunId, "restricted-parent-hash", "provider", "model", "workspace", "running");
        restrictedParentRun.setAgentPrincipalId(restricted.getId());
        chatRunRepository.saveAndFlush(restrictedParentRun);
        sessionGrants.freezeForRun(parentRunId, parentSession.getId().toString(), restricted.getId());
        fixtureRunIds.add(parentRunId);
        bindPrimaryParticipant(parentSession.getId().toString(), restricted.getId().toString());
        String toolCallId = UUID.randomUUID().toString();
        UUID invocationId = seedInvocation(parentSession.getId().toString(), parentRunId, toolCallId, toolName,
                argumentsPreview, "agent");
        return new ParentFixture(parentSession.getId().toString(), parentRunId,
                toolCallId, invocationId, null);
    }

    ParentFixture fixtureInOtherWorkspace() {
        ensureWorkspace();
        Workspace otherWorkspace = workspaceRepository.saveAndFlush(
                TestDataFactory.directAttachWorkspace("Cross-workspace gate test"));
        String otherWorkspaceId = otherWorkspace.getId().toString();
        additionalWorkspaceIds.add(otherWorkspace.getId());
        Session parentSession = new Session(otherWorkspaceId, userId,
                "Cross-workspace parent " + UUID.randomUUID().toString().substring(0, 8));
        parentSession.setId(UUID.randomUUID());
        parentSession.setApprovalMode("auto");
        ChatBindingTestSupport.bindNewChatConnection(parentSession, providerConnectionRepository, apiRequestTemplates, userId);
        sessionRepository.saveAndFlush(parentSession);
        String parentRunId = UUID.randomUUID().toString();
        ChatRun crossWorkspaceRun = new ChatRun(
                parentRunId, parentSession.getId().toString(), userId, otherWorkspaceId,
                "cross-workspace-parent-" + parentRunId, "cross-workspace-parent-hash",
                "provider", "model", "workspace", "running");
        chatRunRepository.saveAndFlush(crossWorkspaceRun);
        sessionGrants.freezeForRun(parentRunId, parentSession.getId().toString(), null);
        String lease = runTokens.issue(java.util.UUID.fromString(parentRunId),
                parentSession.getId(), otherWorkspace.getId(), null,
                com.cc01cc.p.xihe.cp.auth.AgentRunTokenService.ISSUER_DISPATCH).token();
        String toolCallId = UUID.randomUUID().toString();
        UUID invocationId = seedInvocation(parentSession.getId().toString(), parentRunId,
                otherWorkspaceId, userId, toolCallId, "read_file", "{\"path\":\"other.md\"}", "agent");
        return new ParentFixture(parentSession.getId().toString(), parentRunId,
                toolCallId, invocationId, lease);
    }

    ResponseEntity<String> mcpToolCall(String sessionId, String runId,
                                               String toolCallId, String toolName) throws Exception {
        return mcpToolCallWithBearer(sessionId, runId, toolCallId, toolName, leaseForRun(runId, sessionId));
    }

    String leaseForRun(String runId, String sessionId) {
        if (runId == null) {
            return null;
        }
        var run = chatRunRepository.findById(java.util.UUID.fromString(runId)).orElse(null);
        if (run == null) {
            return "xhlease.v1.not-a-lease.signature";
        }
        UUID runPrincipal = run.getAgentPrincipalId() == null ? null : java.util.UUID.fromString(
                run.getAgentPrincipalId().toString());
        return runTokens.issue(run.getId(), java.util.UUID.fromString(run.getSessionId()),
                run.getWorkspaceId() == null ? null : java.util.UUID.fromString(run.getWorkspaceId()),
                runPrincipal, com.cc01cc.p.xihe.cp.auth.AgentRunTokenService.ISSUER_DISPATCH).token();
    }

    ResponseEntity<String> mcpToolCallWithBearer(String sessionId, String runId,
                                                         String toolCallId, String toolName,
                                                         String bearer) throws Exception {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        if (bearer != null) {
            headers.setBearerAuth(bearer);
            if (bearer.startsWith("xhlease.")) {
                headers.remove(HttpHeaders.AUTHORIZATION);
                headers.set(RUN_LEASE_HEADER, bearer);
            }
        }
        headers.set("X-Workspace-Id", workspaceId);
        headers.set("X-Session-Id", sessionId);
        if (runId != null) {
            headers.set("X-Chat-Run-Id", runId);
        }
        if (toolCallId != null) {
            headers.set("X-Tool-Call-Id", toolCallId);
        }
        String body = objectMapper.writeValueAsString(Map.of(
                "jsonrpc", "2.0", "method", "tools/call", "id", 14,
                "params", Map.of("name", toolName, "arguments", Map.of("path", "probe.md"))));
        return restClient.postForEntity(url("/api/v1/mcp"), new HttpEntity<>(body, headers), String.class);
    }

    String parentLeaseFor(String runId, String sessionId) {
        return runTokens.issue(java.util.UUID.fromString(runId), java.util.UUID.fromString(sessionId),
                java.util.UUID.fromString(workspaceId), principalId,
                com.cc01cc.p.xihe.cp.auth.AgentRunTokenService.ISSUER_DISPATCH).token();
    }

    void assertMcpCallRejectedWithCodedEnvelopeWithoutRuntime(
            String sessionId, String runId, String toolCallId, String toolName, String runtimePath,
            WireMockServer runtime) throws Exception {
        assertMcpCallRejectedWithCodedEnvelopeWithoutRuntime(sessionId, runId, toolCallId, toolName,
                runtimePath, runtime, HttpStatus.OK, null);
    }

    void assertMcpCallRejectedWithCodedEnvelopeWithoutRuntime(
            String sessionId, String runId, String toolCallId, String toolName, String runtimePath,
            WireMockServer runtime, HttpStatus expectedStatus, String expectedCode) throws Exception {
        int invocationCountBefore = workspaceMcpInvocationCount();
        int attemptCountBefore = workspaceMcpAttemptCount();
        int approvalCountBefore = approvalCount(sessionId);
        int runtimeCallsBefore = runtime.findAll(postRequestedFor(urlPathEqualTo(runtimePath))
                .withRequestBody(containing("\"method\":\"tools/call\""))).size();
        ResponseEntity<String> response = mcpToolCall(sessionId, runId, toolCallId, toolName);
        assertEquals(expectedStatus, response.getStatusCode());
        tools.jackson.databind.JsonNode body = objectMapper.readTree(response.getBody());
        if (expectedStatus == HttpStatus.OK) {
            tools.jackson.databind.JsonNode result = body.path("result");
            assertTrue(result.path("isError").asBoolean(false),
                    "a refused call must be an error result: " + response.getBody());
            String code = result.path("structuredContent").path("code").asText("");
            assertTrue(code.matches("^[A-Z][A-Z0-9_]{0,63}$"),
                    "the refusal code must be shape-valid metadata, got '" + code + "' in " + response.getBody());
            assertEquals("Tool error: " + code, result.path("content").path(0).path("text").asText(),
                    "the model-visible text stays 'Tool error: CODE': " + response.getBody());
            if (expectedCode != null) {
                assertEquals(expectedCode, code);
            }
        } else if (expectedCode != null) {
            assertEquals(expectedCode, body.path("code").asText());
        }
        assertEquals(invocationCountBefore, workspaceMcpInvocationCount(),
                "rejected call must not create MCP invocations");
        assertEquals(attemptCountBefore, workspaceMcpAttemptCount(), "rejected call must not start attempts");
        assertEquals(approvalCountBefore, approvalCount(sessionId), "rejected call must not create approvals");
        assertEquals(runtimeCallsBefore, runtime.findAll(postRequestedFor(urlPathEqualTo(runtimePath))
                .withRequestBody(containing("\"method\":\"tools/call\""))).size(),
                "rejected call must not dispatch to Runtime");
    }

    int workspaceMcpInvocationCount() {
        return jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM mcp_invocations WHERE CAST(workspace_id AS VARCHAR) = ?",
                Integer.class, workspaceId);
    }

    int invocationAttemptCount(UUID invocationId) {
        return jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM mcp_attempts WHERE invocation_id = ?", Integer.class, invocationId);
    }

    int workspaceMcpAttemptCount() {
        return jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM mcp_attempts attempt JOIN mcp_invocations invocation "
                        + "ON invocation.id = attempt.invocation_id "
                        + "WHERE CAST(invocation.workspace_id AS VARCHAR) = ?",
                Integer.class, workspaceId);
    }

    void revokeReadGrant() {
        AuthorizationGrant grant = grantRepository.findBySubjectTypeAndSubjectId("agent_principal", principalId)
                .stream()
                .filter(candidate -> {
                    tools.jackson.databind.JsonNode permissions = candidate.getPermissions();
                    for (tools.jackson.databind.JsonNode permission : permissions) {
                        if ("action:read".equals(permission.path("actionClass").asText())) {
                            return true;
                        }
                    }
                    return false;
                })
                .findFirst()
                .orElseThrow();
        ArrayNode remaining = objectMapper.createArrayNode();
        for (tools.jackson.databind.JsonNode permission : grant.getPermissions()) {
            if (!"action:read".equals(permission.path("actionClass").asText())) {
                remaining.add(permission);
            }
        }
        grant.setPermissions(remaining);
        grantRepository.saveAndFlush(grant);
    }

    ParentFixture fixture(String toolName, String argumentsPreview) {
        return fixture(toolName, argumentsPreview, "agent");
    }

    ParentFixture fixture(String toolName, String argumentsPreview, String source) {
        return fixture(toolName, argumentsPreview, source, true);
    }

    ParentFixture fixtureWithoutAgentToolCall(String toolName, String argumentsPreview) {
        return fixture(toolName, argumentsPreview, "agent", false);
    }

    ParentFixture fixture(String toolName, String argumentsPreview, String source,
                                  boolean createToolCall) {
        ensureWorkspace();
        Session parentSession = new Session(workspaceId, userId,
                "Parent " + UUID.randomUUID().toString().substring(0, 8));
        parentSession.setId(UUID.randomUUID());
        parentSession.setApprovalMode("auto");
        ChatBindingTestSupport.bindNewChatConnection(parentSession, providerConnectionRepository, apiRequestTemplates, userId);
        sessionRepository.saveAndFlush(parentSession);
        String parentRunId = UUID.randomUUID().toString();
        ChatRun parentRun = new ChatRun(
                parentRunId, parentSession.getId().toString(), userId, workspaceId,
                "parent-" + parentRunId, "parent-hash", "provider", "model", "workspace", "running");
        parentRun.setAgentPrincipalId(principalId);
        chatRunRepository.saveAndFlush(parentRun);
        sessionGrants.freezeForRun(parentRunId, parentSession.getId().toString(), principalId);
        String lease = runTokens.issue(java.util.UUID.fromString(parentRunId),
                parentSession.getId(), java.util.UUID.fromString(workspaceId), principalId,
                com.cc01cc.p.xihe.cp.auth.AgentRunTokenService.ISSUER_DISPATCH).token();
        fixtureRunIds.add(parentRunId);
        bindPrimaryParticipant(parentSession.getId().toString(), principalId.toString());
        String toolCallId = UUID.randomUUID().toString();
        UUID invocationId = null;
        if (createToolCall) {
            invocationId = seedInvocation(parentSession.getId().toString(), parentRunId, toolCallId, toolName,
                    argumentsPreview, source);
        }
        return new ParentFixture(parentSession.getId().toString(), parentRunId,
                toolCallId, invocationId, lease);
    }

    String appendToolCall(ParentFixture parent, String toolName, String source) {
        String toolCallId = UUID.randomUUID().toString();
        seedInvocation(parent.parentSessionId(), parent.parentRunId(), toolCallId, toolName,
                "{}", source);
        return toolCallId;
    }

    String spawnInvocationWithTarget(ParentFixture parent, String targetPrincipalId) {
        String toolCallId = UUID.randomUUID().toString();
        String arguments = "{\"prompt\":\"delegate to explicit target\",\"agentPrincipalId\":\""
                + targetPrincipalId + "\"}";
        seedInvocation(parent.parentSessionId(), parent.parentRunId(), toolCallId, "spawn_agent",
                arguments, "agent");
        return toolCallId;
    }

    UUID seedInvocation(String sessionId, String runId, String toolCallId, String toolName,
                                String argumentsPreview, String source) {
        return seedInvocation(sessionId, runId, workspaceId, userId, toolCallId,
                toolName, argumentsPreview, source);
    }

    UUID seedInvocation(String sessionId, String runId, String invocationWorkspaceId,
                                String invocationUserId, String toolCallId, String toolName,
                                String argumentsPreview, String source) {
        com.cc01cc.p.xihe.cp.mcp.entity.McpInvocation invocation =
                new com.cc01cc.p.xihe.cp.mcp.entity.McpInvocation();
        invocation.setId(UUID.randomUUID());
        invocation.setSessionId(sessionId);
        invocation.setRunId(runId);
        invocation.setWorkspaceId(invocationWorkspaceId);
        invocation.setUserId(invocationUserId);
        invocation.setToolCallId(toolCallId);
        invocation.setToolName(toolName);
        invocation.setSource("agent".equals(source) ? "agent" : "direct_user");
        invocation.setStatus("active");
        invocation.setArgumentsPreview(argumentsPreview);
        return mcpInvocationRepository.saveAndFlush(invocation).getId();
    }

    void ensureWorkspace() {
        if (userId != null) {
            return;
        }
        User user = userRepository.save(new User("spawn-route-" + UUID.randomUUID() + "@test.com",
                "hash", "Spawn route test"));
        userId = user.getId().toString();
        Workspace workspace = workspaceFixture.createOwnedWorkspace("Spawn route test", userId);
        workspaceId = workspace.getId().toString();
        workspaceFixture.bindWorkspaceRole(workspaceId, userId, WorkspaceRole.OWNER);
        configService.putLayer("workspace", "approval-policy", Map.of("mode", "auto"),
                "spawn-route-fixture", UUID.fromString(userId), UUID.fromString(workspaceId));
        AgentPrincipal principal = TestAgentPrincipals.newUserAgentPrincipal(UUID.fromString(userId));
        principal.setName("Spawn route principal");
        principal.setCreatedByUserId(userId);
        principal.setAgentOwnerUserId(UUID.fromString(userId));
        var snapshot = objectMapper.createObjectNode();
        snapshot.set("permissions", objectMapper.createArrayNode());
        principal.setTemplateSnapshot(snapshot);
        principal = agentPrincipalRepository.saveAndFlush(principal);
        principalId = principal.getId();
        AuthorizationGrant spawnGrant = new AuthorizationGrant();
        spawnGrant.setId(UUID.randomUUID());
        spawnGrant.setSubjectType("agent_principal");
        spawnGrant.setSubjectId(principalId);
        spawnGrant.setGranterType("user");
        spawnGrant.setGranterId(UUID.fromString(userId));
        spawnGrant.setSource("template");
        spawnGrant.setPermissions(expectedSessionCapNode());
        grantRepository.saveAndFlush(spawnGrant);
        workspaceAgentRepository.saveAndFlush(new WorkspaceAgent(principalId.toString(), workspaceId,
                expectedSessionCapNode()));
    }

    tools.jackson.databind.node.ArrayNode expectedSessionCapNode() {
        tools.jackson.databind.node.ArrayNode cap = objectMapper.createArrayNode();
        tools.jackson.databind.node.ObjectNode spawn = objectMapper.createObjectNode();
        spawn.put("actionClass", "action:SPAWN_AGENT");
        cap.add(spawn);
        tools.jackson.databind.node.ObjectNode clone = objectMapper.createObjectNode();
        clone.put("actionClass", "action:clone");
        cap.add(clone);
        tools.jackson.databind.node.ObjectNode atom = objectMapper.createObjectNode();
        atom.put("actionClass", "action:read");
        cap.add(atom);
        return cap;
    }

    String expectedSessionCap() {
        return expectedSessionCapNode().toString();
    }

    ResponseEntity<Map> spawnRequest(String parentRunId, String toolCallId, String bearer) {
        return postSpawn(Map.of("parentRunId", parentRunId, "toolCallId", toolCallId), bearer, null);
    }

    ResponseEntity<Map> spawnWithLease(ParentFixture parent, String toolCallId) {
        return postSpawnWithLease(Map.of("parentRunId", parent.parentRunId(), "toolCallId", toolCallId),
                parent.lease(), null);
    }

    ResponseEntity<Map> postSpawn(Map<String, Object> body, String bearer) {
        return postSpawn(body, bearer, null);
    }

    ResponseEntity<Map> postSpawn(Map<String, Object> body, String bearer, String approvalRequestId) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        if (bearer != null) {
            headers.setBearerAuth(bearer);
        }
        if (approvalRequestId != null) {
            headers.set(AgentSpawnAuthorizationService.APPROVAL_GRANT_HEADER, approvalRequestId);
        }
        return restClient.exchange(url("/internal/v1/agents/spawn"), HttpMethod.POST,
                new HttpEntity<>(body, headers), Map.class);
    }

    ResponseEntity<Map> postSpawnWithLease(Map<String, Object> body, String lease,
                                                   String approvalRequestId) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        if (lease != null) {
            headers.set(RUN_LEASE_HEADER, lease);
        }
        if (approvalRequestId != null) {
            headers.set(AgentSpawnAuthorizationService.APPROVAL_GRANT_HEADER, approvalRequestId);
        }
        return restClient.exchange(url("/internal/v1/agents/spawn"), HttpMethod.POST,
                new HttpEntity<>(body, headers), Map.class);
    }

    HttpHeaders spawnContextHeaders(ParentFixture parent) {
        HttpHeaders headers = new HttpHeaders();
        headers.set("X-Chat-Run-Id", parent.parentRunId);
        headers.set("X-Tool-Call-Id", parent.toolCallId);
        return headers;
    }

    static String mcpSpawnBody(String prompt) {
        return "{\"jsonrpc\":\"2.0\",\"method\":\"tools/call\",\"id\":7,"
                + "\"params\":{\"name\":\"spawn_agent\",\"arguments\":{\"prompt\":\""
                + prompt + "\"}}}";
    }

    int approvalCount(String sessionId) {
        return jdbcTemplate.queryForObject(
                "SELECT count(*) FROM approval_requests WHERE CAST(session_id AS VARCHAR) = ?",
                Integer.class, sessionId);
    }

    int refusedAuditCount(String toolCallId) {
        return jdbcTemplate.queryForObject(
                "SELECT count(*) FROM audit_logs WHERE action = 'agent_spawn_refused' "
                        + "AND resource_id = ? AND details LIKE ?",
                Integer.class, sessionIdForToolCall(toolCallId), "%" + toolCallId + "%");
    }

    String sessionIdForToolCall(String toolCallId) {
        return jdbcTemplate.queryForObject(
                "SELECT CAST(session_id AS VARCHAR) FROM mcp_invocations WHERE CAST(tool_call_id AS VARCHAR) = ?",
                String.class, toolCallId);
    }

    void assertNoWrites(Runnable assertions) {
        int sessionsBefore = sessionCount();
        int runsBefore = runCount();
        int grantsBefore = grantCount();
        assertions.run();
        assertEquals(sessionsBefore, sessionCount());
        assertEquals(runsBefore, runCount());
        assertEquals(grantsBefore, grantCount());
    }

    int sessionCount() {
        return jdbcTemplate.queryForObject(
                "SELECT count(*) FROM sessions WHERE CAST(workspace_id AS VARCHAR) = ?",
                Integer.class, workspaceId);
    }

    int runCount() {
        return jdbcTemplate.queryForObject(
                "SELECT count(*) FROM chat_runs WHERE CAST(workspace_id AS VARCHAR) = ?",
                Integer.class, workspaceId);
    }

    int grantCount() {
        return jdbcTemplate.queryForObject(
                "SELECT count(*) FROM grants WHERE subject_type = 'agent_principal' "
                        + "AND CAST(subject_id AS VARCHAR) = ?",
                Integer.class, principalId.toString());
    }
}
