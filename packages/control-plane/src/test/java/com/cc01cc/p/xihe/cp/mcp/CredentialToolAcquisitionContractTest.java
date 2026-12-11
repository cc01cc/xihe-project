package com.cc01cc.p.xihe.cp.mcp;

import org.springframework.jdbc.core.JdbcTemplate;

import com.cc01cc.p.xihe.cp.support.TestWorkspaceCleanup;

import com.cc01cc.p.xihe.cp.support.TestAgentPrincipals;
import com.cc01cc.p.xihe.cp.integration.WorkspaceFixture;

import com.cc01cc.p.xihe.cp.AbstractIntegrationTest;
import com.cc01cc.p.xihe.cp.chat.ApprovalDecision;
import com.cc01cc.p.xihe.cp.chat.ApprovalService;
import com.cc01cc.p.xihe.cp.config.ConfigService;
import com.cc01cc.p.xihe.cp.credentials.CredentialService;
import com.cc01cc.p.xihe.cp.util.CredentialTokenFormat;
import com.cc01cc.p.xihe.cp.principal.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.policy.entity.AuthorizationGrant;
import com.cc01cc.p.xihe.cp.chat.entity.ChatApproval;
import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
import com.cc01cc.p.xihe.cp.credentials.entity.Credential;
import com.cc01cc.p.xihe.cp.credentials.entity.CredentialEvent;
import com.cc01cc.p.xihe.cp.mcp.entity.McpInvocation;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.workspace.entity.Workspace;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceAgent;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceRole;
import com.cc01cc.p.xihe.cp.principal.repository.AgentPrincipalRepository;
import com.cc01cc.p.xihe.cp.policy.repository.AuthorizationGrantRepository;
import com.cc01cc.p.xihe.cp.chat.repository.ChatApprovalRepository;
import com.cc01cc.p.xihe.cp.chat.repository.ChatRunRepository;
import com.cc01cc.p.xihe.cp.config.repository.ConfigJpaRepository;
import com.cc01cc.p.xihe.cp.config.repository.ConfigAuditRepository;
import com.cc01cc.p.xihe.cp.credentials.repository.CredentialEventRepository;
import com.cc01cc.p.xihe.cp.credentials.repository.CredentialLeaseRepository;
import com.cc01cc.p.xihe.cp.credentials.repository.CredentialRepository;
import com.cc01cc.p.xihe.cp.mcp.repository.McpInvocationRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionRepository;
import com.cc01cc.p.xihe.cp.auth.repository.UserRepository;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceAgentRepository;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceRepository;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.client.HttpClientErrorException;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import com.sun.net.httpserver.HttpServer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * PLAN-0497 M2 (T2.1 的 CP 契约面; contract: 0497 verify V3/V5 + design §方案 2):
 * the acquire_credential MCP path over the real HTTP tool surface —
 * - V3: a principal without credential_use is denied before any approval is created;
 * - V5: with askActionClasses=credential_use (manual) the call parks as
 *   APPROVAL_REQUIRED (payload carries no value), the decision approves it, and
 *   the replayed call delivers;
 * - delivery: the response carries the value exactly once while every durable
 *   surface (lease/events/invocation preview/approvals/audit stream) stays value-free.
 */
class CredentialToolAcquisitionContractTest extends AbstractIntegrationTest {

    @Autowired
    private JdbcTemplate jdbcTemplate;

    private static final String ACQUIRE_TOOL = "acquire_credential";
    private static final String DELIVERED_SECRET = "acquire-contract-secret-424242";

    private static HttpServer agentServer;
    private static final AtomicInteger AGENT_APPROVAL_HITS = new AtomicInteger();

    /**
     * decide() notifies the Agent process (ApprovalAgentClient) — a fake agent
     * endpoint keeps the approval loop real without a second process
     * (same pattern as ApprovalIntegrationTest).
     */
    @DynamicPropertySource
    static void configureFakeAgent(DynamicPropertyRegistry registry) {
        try {
            agentServer = HttpServer.create(new InetSocketAddress(0), 0);
            agentServer.createContext("/internal/v1/agent/approval/respond", exchange -> {
                AGENT_APPROVAL_HITS.incrementAndGet();
                exchange.getRequestBody().readAllBytes();
                byte[] body = "{\"status\":\"accepted\"}".getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", MediaType.APPLICATION_JSON_VALUE);
                exchange.sendResponseHeaders(200, body.length);
                try (OutputStream output = exchange.getResponseBody()) {
                    output.write(body);
                }
            });
            agentServer.createContext("/internal/v1/agent/health", exchange -> {
                byte[] body = ("{\"status\":\"ok\",\"liveness\":\"up\",\"llmReady\":\"ready\","
                        + "\"configRevision\":\"test-revision\"}").getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", MediaType.APPLICATION_JSON_VALUE);
                exchange.sendResponseHeaders(200, body.length);
                try (OutputStream output = exchange.getResponseBody()) {
                    output.write(body);
                }
            });
            agentServer.start();
        } catch (IOException e) {
            throw new ExceptionInInitializerError(e);
        }
        registry.add("cp.agent-base-url", () -> "http://localhost:" + agentServer.getAddress().getPort());
    }

    @AfterAll
    static void stopFakeAgent() {
        if (agentServer != null) {
            agentServer.stop(0);
        }
    }

    @Autowired private UserRepository userRepository;
    @Autowired private WorkspaceRepository workspaceRepository;
    @Autowired private WorkspaceFixture workspaceFixture;
    @Autowired private AgentPrincipalRepository agentPrincipalRepository;
    @Autowired private WorkspaceAgentRepository workspaceAgentRepository;
    @Autowired private SessionRepository sessionRepository;
    @Autowired private ChatRunRepository chatRunRepository;
    @Autowired private com.cc01cc.p.xihe.cp.auth.AgentRunTokenService runTokens;
    @Autowired private AuthorizationGrantRepository grantRepository;
    @Autowired private McpInvocationRepository mcpInvocationRepository;
    @Autowired private CredentialRepository credentialRepository;
    @Autowired private CredentialLeaseRepository credentialLeaseRepository;
    @Autowired private CredentialEventRepository credentialEventRepository;
    @Autowired private ChatApprovalRepository chatApprovalRepository;
    @Autowired private ConfigJpaRepository configJpaRepository;
    @Autowired private ConfigAuditRepository configAuditRepository;
    @Autowired private CredentialService credentialService;
    @Autowired private ApprovalService approvalService;
    @Autowired private ConfigService configService;
    @Autowired private com.cc01cc.p.xihe.cp.chat.service.SessionGrantService sessionGrants;
    @Autowired private ObjectMapper objectMapper;

    private String userId;
    private String workspaceId;
    private String sessionId;
    private String runId;
    private UUID principalId;
    private Credential leaseCredential;
    private Credential revealCredential;
    private final java.util.List<UUID> configRowIds = new java.util.ArrayList<>();
    private ch.qos.logback.core.read.ListAppender<
            ch.qos.logback.classic.spi.ILoggingEvent> auditAppender;

    @BeforeEach
    void setUpCredentialFixture() {
        credentialLeaseRepository.deleteAll();
        auditAppender = new ch.qos.logback.core.read.ListAppender<>();
        auditAppender.start();
        ((ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger("AUDIT"))
                .addAppender(auditAppender);

        User user = userRepository.save(new User("acquire-contract-" + UUID.randomUUID() + "@test.com", "hash",
                "Acquire contract"));
        userId = user.getId().toString();
        Workspace workspace = workspaceFixture.createOwnedWorkspace("Acquire contract", user.getId().toString());
        workspaceId = workspace.getId().toString();
        workspaceFixture.bindWorkspaceRole(workspaceId, userId, WorkspaceRole.OWNER);

        leaseCredential = credentialService.create(new CredentialService.CreateRequest(
                "USER", userId, "leased-contract", "token", "lease",
                CredentialService.SecretPayload.ofToken(DELIVERED_SECRET)), null);
        revealCredential = credentialService.create(new CredentialService.CreateRequest(
                "USER", userId, "revealed-contract", "token", "reveal",
                CredentialService.SecretPayload.ofToken("reveal-only-secret")), null);

        // Both credentials ride the three snapshot layers so the reveal call reaches
        // the tier gate (a grant miss would 403 before the gate is exercised).
        principalId = seedPrincipalWithCredentialUse(leaseCredential, revealCredential);

        Session session = new Session(workspaceId, userId, "acquire-contract-session");
        session.setId(UUID.randomUUID());
        session.setApprovalMode("manual");
        session.setConfigSnapshot(objectMapper.createObjectNode());
        sessionRepository.saveAndFlush(session);
        bindPrimaryParticipant(session.getId().toString(), principalId.toString());
        sessionId = session.getId().toString();

        runId = UUID.randomUUID().toString();
        ChatRun run = new ChatRun(
                runId, sessionId, userId, workspaceId,
                "acquire-contract-" + runId, "acquire-contract-hash",
                "provider", "model", "workspace", "running");
        run.setAgentPrincipalId(principalId);
        chatRunRepository.saveAndFlush(run);
        sessionGrants.freezeForRun(runId, sessionId, principalId);
    }

    @AfterEach
    void cleanCredentialFixture() {
        ((ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger("AUDIT"))
                .detachAppender(auditAppender);
        auditAppender.stop();
        if (!configRowIds.isEmpty()) {
            configRowIds.forEach(id -> configAuditRepository.deleteAll(
                    configAuditRepository.findByConfigIdOrderByChangedAtDesc(id.toString())));
            configRowIds.forEach(configJpaRepository::deleteById);
            configRowIds.clear();
        }
        credentialLeaseRepository.deleteAll();
        if (leaseCredential != null) {
            credentialRepository.deleteById(leaseCredential.getId());
        }
        if (revealCredential != null) {
            credentialRepository.deleteById(revealCredential.getId());
        }
        chatApprovalRepository.findAll().stream()
                .filter(approval -> sessionId.equals(approval.getSessionId()))
                .forEach(chatApprovalRepository::delete);
        // mcp_invocations are kept: each fixture seeds its own run/toolCall pair,
        // and their dispatch history rows would block the delete anyway (V65-era
        // fixture isolation relies on run scoping instead).
        if (runId != null) {
            chatRunRepository.deleteById(UUID.fromString(runId));
        }
        if (sessionId != null) {
            sessionRepository.deleteById(UUID.fromString(sessionId));
        }
        if (principalId != null) {
            workspaceAgentRepository.deleteAll(workspaceAgentRepository.findByIdPrincipalId(principalId));
            grantRepository.deleteAll(grantRepository.findBySubjectTypeAndSubjectId(
                    "agent_principal", principalId));
            agentPrincipalRepository.deleteById(principalId);
        }
        if (userId != null) {
            UUID userUuid = UUID.fromString(userId);
            grantRepository.deleteAll(grantRepository.findBySubjectTypeAndSubjectId("user", userUuid));
            if (workspaceId != null) {
                UUID workspaceUuid = UUID.fromString(workspaceId);
                workspaceFixture.unbindWorkspace(workspaceUuid);
                TestWorkspaceCleanup.deleteWorkspace(jdbcTemplate, workspaceUuid);
            }
            userRepository.deleteById(userUuid);
        }
    }

    @Test
    void acquireIssuesAVariableTokenWhileEveryDurableSurfaceStaysValueFree() throws Exception {
        ResponseEntity<String> response = acquireCall(
                leaseCredential.getId().toString(), null, UUID.randomUUID().toString());

        assertEquals(HttpStatus.OK, response.getStatusCode(), response.getBody());
        assertFalse(response.getBody().contains(DELIVERED_SECRET),
                "the model-facing result must not carry the credential value");
        String variableToken = objectMapper.readTree(response.getBody())
                .path("result").path("structuredContent").path("token").asText();
        assertTrue(CredentialTokenFormat.isToken(variableToken),
                "the model receives only a fixed-shape variable token: " + response.getBody());

        assertEquals(1, credentialLeaseRepository.findAll().size());
        var lease = credentialLeaseRepository.findAll().get(0);
        assertNull(lease.getRedeemedAt(),
                "the reusable variable lease is not consumed by issuance");
        assertEquals(1, lease.getExpectedRevision());

        List<String> eventTypes = credentialEventRepository
                .findByCredentialIdOrderByCreatedAtDesc(leaseCredential.getId().toString())
                .stream()
                .map(CredentialEvent::getEventType)
                .toList();
        assertTrue(eventTypes.contains(CredentialEvent.TYPE_LEASE_ISSUED));
        assertFalse(eventTypes.contains(CredentialEvent.TYPE_LEASE_REDEEMED));

        // No approval is created on the allow path.
        assertEquals(0, approvalsForSession());

        // The durable invocation preview carries the id, never the value.
        McpInvocation invocation = mcpInvocationRepository.findAll().stream()
                .filter(row -> runId.equals(row.getRunId()))
                .findFirst()
                .orElseThrow();
        assertTrue(invocation.getArgumentsPreview().contains(leaseCredential.getId().toString()));
        assertFalse(invocation.getArgumentsPreview().contains(DELIVERED_SECRET));
        assertFalse(invocation.getArgumentsPreview().contains(variableToken));

        // The audit stream never sees the value (I5).
        String auditText = auditAppender.list.stream()
                .map(event -> event.getFormattedMessage())
                .collect(java.util.stream.Collectors.joining("\n"));
        assertFalse(auditText.contains(DELIVERED_SECRET));
        assertFalse(auditText.contains(variableToken),
                "the variable token is not an audit value");
        assertTrue(auditText.contains("credential_lease_issued"));

        // The reveal tier never rides the lease channel (decision #7).
        ResponseEntity<String> revealResponse = acquireCall(
                revealCredential.getId().toString(), null, UUID.randomUUID().toString());
        assertEquals(HttpStatus.OK, revealResponse.getStatusCode(), revealResponse.getBody());
        assertTrue(revealResponse.getBody().contains("CREDENTIAL_TIER_MISMATCH"),
                "reveal-tier credentials are rejected by the tier gate: " + revealResponse.getBody());
    }

    @Test
    void grantDenyStopsBeforeAnyApprovalIsCreated() throws Exception {
        // Remove the credential_use grant: the evaluation layer must deny before ask.
        grantRepository.deleteAll(grantRepository.findBySubjectTypeAndSubjectId(
                "agent_principal", principalId));

        ResponseEntity<String> response = acquireCall(
                leaseCredential.getId().toString(), null, UUID.randomUUID().toString());

        // 2026-11-04 裁定（87e630f2「pre-dispatch 拒绝改走工具结果信封，不再裸 403」）：
        // 原断言期待 problem+403，已过时；现在载体是 JSON-RPC result（200 + isError + 结构化 code），
        // 但"拒绝且不产生 approval / 不签发 lease"这两条不变量原样保留。
        assertEquals(HttpStatus.OK, response.getStatusCode(), response.getBody());
        String deniedBody = response.getBody();
        assertTrue(deniedBody.contains("\"isError\":true"),
                "a pre-dispatch deny is a tool result envelope now: " + deniedBody);
        assertTrue(deniedBody.contains("TOOL_GRANT_DENIED"),
                "the decision must stay machine-readable in structuredContent.code: " + deniedBody);
        assertEquals(0, approvalsForSession(),
                "V3: a grant deny must not create a pending approval");
        assertEquals(0, credentialLeaseRepository.findAll().size(),
                "a denied call must not issue a lease");
    }

    @Test
    void manualAskParksPendingThenDeliversAfterApproval() throws Exception {
        configureManualAskForCredentialUse();

        String toolCallId = UUID.randomUUID().toString();
        ResponseEntity<String> parked = acquireCall(
                leaseCredential.getId().toString(), null, toolCallId);
        assertTrue(parked.getBody().contains("APPROVAL_REQUIRED"),
                "V5: manual ask must park the call: " + parked.getBody());
        assertEquals(1, approvalsForSession());

        String requestId = extractApprovalRequestId(parked.getBody());
        assertNotNull(requestId);

        // The approval payload (request body) carries the credential id, never the value.
        ChatApproval pending = chatApprovalRepository.findAll().stream()
                .filter(approval -> requestId.equals(approval.getRequestId().toString()))
                .findFirst()
                .orElseThrow();
        assertFalse(objectMapper.writeValueAsString(pending).contains(DELIVERED_SECRET),
                "the approval record must not contain the credential value");
        assertTrue(objectMapper.writeValueAsString(pending).contains(
                leaseCredential.getId().toString()));

        approvalService.decide(requestId, userId, workspaceId,
                new ApprovalDecision(ApprovalDecision.Kind.ONCE, null, null, null, null));

        ResponseEntity<String> replay = acquireCall(
                leaseCredential.getId().toString(), requestId, toolCallId);
        assertEquals(HttpStatus.OK, replay.getStatusCode(), replay.getBody());
        String replayToken = objectMapper.readTree(replay.getBody())
                .path("result").path("structuredContent").path("token").asText();
        assertTrue(CredentialTokenFormat.isToken(replayToken),
                "the approved replay must issue a variable token: " + replay.getBody());
        assertFalse(replay.getBody().contains(DELIVERED_SECRET));

        // Approvals never carry the value, before or after the decision.
        String approvalText = chatApprovalRepository.findAll().stream()
                .map(row -> safeJson(row))
                .collect(java.util.stream.Collectors.joining("\n"));
        assertFalse(approvalText.contains(DELIVERED_SECRET));
    }

    // ── fixture helpers ──────────────────────────────────────────────────

    private UUID seedPrincipalWithCredentialUse(Credential... credentials) {
        AgentPrincipal principal = TestAgentPrincipals.newUserAgentPrincipal(UUID.fromString(userId));
        principal.setName("Acquire contract principal");
        principal.setCreatedByUserId(UUID.fromString(userId).toString());
        ObjectNode snapshot = objectMapper.createObjectNode();
        snapshot.set("permissions", credentialUseSnapshot(credentials));
        principal.setTemplateSnapshot(snapshot);
        principal = agentPrincipalRepository.saveAndFlush(principal);

        AuthorizationGrant grant = new AuthorizationGrant();
        grant.setId(UUID.randomUUID());
        grant.setSubjectType("agent_principal");
        grant.setSubjectId(principal.getId());
        grant.setGranterType("user");
        grant.setGranterId(UUID.fromString(userId));
        grant.setSource("assigned");
        grant.setPermissions(credentialUseSnapshot(credentials));
        grantRepository.saveAndFlush(grant);

        workspaceAgentRepository.saveAndFlush(new WorkspaceAgent(
                principal.getId().toString(), workspaceId, credentialUseSnapshot(credentials)));
        return principal.getId();
    }

    private ArrayNode credentialUseSnapshot(Credential... credentials) {
        ArrayNode atoms = objectMapper.createArrayNode();
        for (Credential credential : credentials) {
            ObjectNode atom = objectMapper.createObjectNode();
            atom.put("actionClass", "credential_use");
            atom.put("resource", "credential:" + credential.getId());
            atoms.add(atom);
        }
        return atoms;
    }

    private void configureManualAskForCredentialUse() {
        configService.putLayer("workspace", "approval-policy",
                Map.of("askActionClasses", "[\"credential_use\"]"),
                "acquire-contract", UUID.fromString(userId), UUID.fromString(workspaceId));
        configJpaRepository.findByUserIdAndDomain(UUID.fromString(userId), "approval-policy")
                .forEach(row -> configRowIds.add(row.getId()));
    }

    private ResponseEntity<String> acquireCall(String credentialId, String approvalRequestId,
                                               String toolCallId) throws Exception {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("x-xh-run-lease", runTokens.issue(UUID.fromString(runId),
                UUID.fromString(sessionId), UUID.fromString(workspaceId), principalId,
                com.cc01cc.p.xihe.cp.auth.AgentRunTokenService.ISSUER_DISPATCH).token());
        headers.set("X-Workspace-Id", workspaceId);
        headers.set("X-Session-Id", sessionId);
        headers.set("X-Chat-Run-Id", runId);
        headers.set("X-Tool-Call-Id", toolCallId);
        if (approvalRequestId != null) {
            headers.set("X-Xihe-Approval-Request-Id", approvalRequestId);
        }
        ObjectNode arguments = objectMapper.createObjectNode();
        arguments.put("credentialId", credentialId);
        String body = objectMapper.writeValueAsString(Map.of(
                "jsonrpc", "2.0",
                "method", "tools/call",
                "id", 21,
                "params", Map.of("name", ACQUIRE_TOOL, "arguments", arguments)));
        try {
            return restClient.postForEntity(
                    url("/api/v1/mcp"), new HttpEntity<>(body, headers), String.class);
        } catch (HttpClientErrorException e) {
            // The manual-approval case intentionally returns a 409 JSON-RPC frame.
            return ResponseEntity.status(e.getStatusCode()).body(e.getResponseBodyAsString());
        }
    }

    private String extractApprovalRequestId(String responseBody) throws Exception {
        return objectMapper.readTree(responseBody)
                .path("error").path("data").path("approvalRequestId").asText(null);
    }

    private int approvalsForSession() {
        return (int) chatApprovalRepository.findAll().stream()
                .filter(approval -> sessionId.equals(approval.getSessionId()))
                .count();
    }

    private String safeJson(Object row) {
        try {
            return objectMapper.writeValueAsString(row);
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }
}
