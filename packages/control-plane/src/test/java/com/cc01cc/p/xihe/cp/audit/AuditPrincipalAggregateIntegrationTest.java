package com.cc01cc.p.xihe.cp.audit;

import com.cc01cc.p.xihe.cp.AbstractReusableIntegrationTest;
import com.cc01cc.p.xihe.cp.auth.AuthResponse;
import com.cc01cc.p.xihe.cp.auth.RegisterRequest;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.integration.TestDataFactory;
import com.cc01cc.p.xihe.cp.integration.WorkspaceFixture;
import com.cc01cc.p.xihe.cp.chat.repository.ChatRunRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionRepository;
import com.cc01cc.p.xihe.cp.auth.repository.UserRepository;
import tools.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * task-1238 (B5): the principal aggregate against a real PostgreSQL schema.
 *
 * <p>Fixture: two principals of the owner, one run each, plus tool calls on both runs, plus a third
 * principal that belongs to another user (the cross-owner negative). Two of the four assertions are
 * deliberately <b>two-sided</b>: the view's counts are printed next to the {@code chat_runs} /
 * {@code mcp_invocations} counts that a manual query returns, so "the view agrees with the table"
 * is a reading rather than a claim.</p>
 */
class AuditPrincipalAggregateIntegrationTest extends AbstractReusableIntegrationTest {

    @Autowired private WorkspaceFixture workspaceFixture;
    @Autowired private UserRepository userRepository;
    @Autowired private SessionRepository sessionRepository;
    @Autowired private ChatRunRepository chatRunRepository;
    @Autowired private JdbcTemplate jdbcTemplate;
    @Autowired private AuditReadService auditReadService;
    @Autowired private AuditLogger auditLogger;
    @Autowired private ObjectMapper objectMapper;

    private String userId;
    private String otherUserId;
    private String workspaceId;
    private String token;

    private UUID principalAlpha;
    private UUID principalBeta;
    private UUID foreignPrincipal;
    private UUID runAlpha;
    private UUID runBeta;

    @BeforeEach
    void seedTwoPrincipals() {
        String ownerEmail = newEmail("principal-audit-owner");
        token = register(ownerEmail);
        User owner = userRepository.findByEmail(ownerEmail).orElseThrow();
        userId = owner.getId().toString();
        workspaceId = workspaceFixture.ensureOwnedWorkspace(UUID.fromString(userId)).getId().toString();

        String otherEmail = newEmail("principal-audit-other");
        register(otherEmail);
        User other = userRepository.findByEmail(otherEmail).orElseThrow();
        otherUserId = other.getId().toString();
        String otherWorkspaceId = workspaceFixture.ensureOwnedWorkspace(
                UUID.fromString(otherUserId)).getId().toString();

        principalAlpha = insertPrincipal("principal-alpha", userId);
        principalBeta = insertPrincipal("principal-beta", userId);
        foreignPrincipal = insertPrincipal("principal-foreign", otherUserId);

        Session session = new Session(workspaceId, userId, "Principal audit session");
        session.setId(UUID.randomUUID());
        session.setConfigSnapshot(objectMapper.createObjectNode());
        String sessionId = sessionRepository.save(session).getId().toString();

        runAlpha = saveRun(sessionId, userId, workspaceId, "principal-audit-key-1",
                principalAlpha, "succeeded", "success");
        runBeta = saveRun(sessionId, userId, workspaceId, "principal-audit-key-2",
                principalBeta, "running", null);

        /* run alpha: 2 tool calls (completed + failed); run beta: 1 (completed). */
        insertInvocation(runAlpha, sessionId, userId, workspaceId, "write_file", "completed");
        insertInvocation(runAlpha, sessionId, userId, workspaceId, "read_file", "failed");
        insertInvocation(runBeta, sessionId, userId, workspaceId, "write_file", "completed");

        /* other user's run answered by the foreign principal — must never appear in the owner view */
        Session otherSession = new Session(otherWorkspaceId, otherUserId, "Foreign principal session");
        otherSession.setId(UUID.randomUUID());
        otherSession.setConfigSnapshot(objectMapper.createObjectNode());
        String otherSessionId = sessionRepository.save(otherSession).getId().toString();
        saveRun(otherSessionId, otherUserId, otherWorkspaceId, "principal-audit-key-3",
                foreignPrincipal, "succeeded", "success");
    }

    @Test
    void aggregateReturnsOneRowPerPrincipalAndAgreesWithDirectSql() {
        AuditReadService.PrincipalAuditSummary summary =
                auditReadService.principalSummary(userId, null, null, null, 50);

        assertEquals(2, summary.principals().size(),
                "one row per principal the caller actually ran; got " + summary.principals());
        Map<UUID, AuditReadService.PrincipalAuditRow> byId = new LinkedHashMap<>();
        summary.principals().forEach(row -> byId.put(row.principalId(), row));
        assertFalse(byId.containsKey(foreignPrincipal),
                "another user's principal must not surface: the owner predicate is part of the same WHERE");

        AuditReadService.PrincipalAuditRow alpha = byId.get(principalAlpha);
        assertNotNull(alpha, "principal alpha must be present");
        assertEquals("principal-alpha", alpha.principalName());
        assertEquals(1L, alpha.runCount());
        assertEquals(2L, alpha.toolCallCount());
        assertEquals(Map.of("success", 1L), alpha.runOutcomes());
        assertEquals(Map.of("completed", 1L, "failed", 1L), alpha.toolOutcomes());

        AuditReadService.PrincipalAuditRow beta = byId.get(principalBeta);
        assertNotNull(beta, "principal beta must be present");
        assertEquals(1L, beta.runCount());
        assertEquals(1L, beta.toolCallCount());
        assertEquals(Map.of("in_flight", 1L), beta.runOutcomes(),
                "a run without terminal_outcome is reported as in_flight, never dropped");

        long runsAlpha = countRuns(principalAlpha);
        long toolsAlpha = countToolCalls(principalAlpha);
        System.out.printf("task-1238 two-sided reading: view alpha runs=%d tools=%d | sql runs=%d tools=%d%n",
                alpha.runCount(), alpha.toolCallCount(), runsAlpha, toolsAlpha);
        assertEquals(runsAlpha, alpha.runCount(), "view run count must equal the chat_runs count");
        assertEquals(toolsAlpha, alpha.toolCallCount(),
                "view tool count must equal the mcp_invocations-joined-to-chat_runs count");
        assertEquals(1L, runsAlpha);
        assertEquals(2L, toolsAlpha);

        assertEquals(1L, countRuns(principalBeta));
        assertEquals(1L, countToolCalls(principalBeta));
    }

    @Test
    void singlePrincipalRefusalIsIndistinguishableAndAudited() {
        CpApiException serviceError = assertThrows(CpApiException.class,
                () -> auditReadService.principalSummaryForCaller(userId, foreignPrincipal, null, null));
        assertEquals(HttpStatus.FORBIDDEN, serviceError.getStatus());
        assertEquals("PRINCIPAL_NOT_VISIBLE", serviceError.getCode());

        ResponseEntity<Map> response = get("/api/v1/audit/entries/principals/" + foreignPrincipal);
        assertEquals(HttpStatus.FORBIDDEN, response.getStatusCode(), String.valueOf(response.getBody()));
        assertEquals("PRINCIPAL_NOT_VISIBLE", response.getBody().get("code"));

        Map<String, AuditLogger.AuditRecord> records = auditLogger.getRecentRecords();
        AuditLogger.AuditRecord denied = records.get("null:audit:principal_summary_denied");
        assertNotNull(denied, "a refused principal probe must be written to the audit sink; keys="
                + records.keySet());
        assertTrue(denied.detail().contains(foreignPrincipal.toString()),
                "the audit record must name the probed principal: " + denied.detail());
        assertTrue(denied.detail().contains(userId),
                "the audit record must name the actor: " + denied.detail());

        /* the same request for a principal the caller does run is served, not refused */
        ResponseEntity<Map> ok = get("/api/v1/audit/entries/principals/" + principalAlpha);
        assertEquals(HttpStatus.OK, ok.getStatusCode(), String.valueOf(ok.getBody()));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> rows = (List<Map<String, Object>>) ok.getBody().get("principals");
        assertEquals(1, rows.size());
        assertEquals(principalAlpha.toString(), rows.get(0).get("principalId"));
        assertFalse(ok.getBody().toString().contains("userId"),
                "the principal view must not emit the owner id: " + ok.getBody());
    }

    @Test
    void listPrincipalFilterCannotWidenTheOwnerScope() {
        Map<String, Object> own = listOk("?principalId=" + principalAlpha);
        assertEquals(3L, total(own),
                "run alpha plus its two tool calls; entries=" + entries(own));

        for (Map<String, Object> entry : entries(own)) {
            String runId = String.valueOf(entry.get("runId"));
            assertEquals(runAlpha.toString(), runId,
                    "every row must belong to the filtered principal's run: " + entry);
        }

        Map<String, Object> foreign = listOk("?principalId=" + foreignPrincipal);
        assertEquals(0L, total(foreign),
                "the owner predicate must still win over the principal filter");
        assertTrue(entries(foreign).isEmpty());
    }

    @Test
    void windowSelectsOnlyEventsInsideIt() {
        Instant future = Instant.now().plusSeconds(3600);
        AuditReadService.PrincipalAuditSummary empty =
                auditReadService.principalSummary(userId, null, future, future.plusSeconds(60), 50);
        assertTrue(empty.principals().isEmpty(), "a window after every event yields no principal");
    }

    // ------------------------------------------------------------------
    // fixture + HTTP helpers
    // ------------------------------------------------------------------

    private UUID insertPrincipal(String name, String createdBy) {
        UUID id = UUID.randomUUID();
        // task-1855 / D-2002: V247 makes agent_owner_user_id NOT NULL and enforces an ACTIVE human
        // owner at insert time; created_by_user_id alone no longer satisfies the trigger.
        jdbcTemplate.update("INSERT INTO agent_principals"
                        + " (id, name, created_by_user_id, agent_owner_user_id, origin)"
                        + " VALUES (?, ?, ?, ?, 'USER')",
                id, name, UUID.fromString(createdBy), UUID.fromString(createdBy));
        return id;
    }

    private UUID saveRun(String sessionId, String ownerId, String wsId, String idempotencyKey,
                         UUID principalId, String status, String terminalOutcome) {
        UUID id = UUID.randomUUID();
        ChatRun run = new ChatRun(id.toString(), sessionId, ownerId, wsId, idempotencyKey,
                "hash", "provider", "audit-model", "workspace", status);
        run.setAgentPrincipalId(principalId);
        if (terminalOutcome != null) {
            run.setTerminalAt(Instant.now());
            run.setTerminalOutcome(terminalOutcome);
        }
        chatRunRepository.saveAndFlush(run);
        return id;
    }

    private void insertInvocation(UUID runId, String sessionId, String ownerId, String wsId,
                                  String toolName, String status) {
        UUID id = UUID.randomUUID();
        jdbcTemplate.update("INSERT INTO mcp_invocations (id, tool_call_id, run_id, session_id,"
                        + " workspace_id, user_id, source, tool_name, status, started_at,"
                        + " finished_at, created_at)"
                        + " VALUES (?, ?, ?, ?, ?, ?, 'agent', ?, ?, NOW(), NOW(), NOW())",
                id, UUID.randomUUID(), runId, UUID.fromString(sessionId), UUID.fromString(wsId),
                UUID.fromString(ownerId), toolName, status);
    }

    private long countRuns(UUID principalId) {
        Long value = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM chat_runs WHERE user_id = ? AND agent_principal_id = ?",
                Long.class, UUID.fromString(userId), principalId);
        return value == null ? 0L : value;
    }

    private long countToolCalls(UUID principalId) {
        Long value = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM mcp_invocations m JOIN chat_runs r ON r.id = m.run_id"
                        + " WHERE r.user_id = ? AND r.agent_principal_id = ?",
                Long.class, UUID.fromString(userId), principalId);
        return value == null ? 0L : value;
    }

    private static String newEmail(String prefix) {
        return prefix + "-" + UUID.randomUUID() + "@test.com";
    }

    private String register(String email) {
        ResponseEntity<AuthResponse> response = restClient.postForEntity(
                baseUrl + "/api/v1/auth/register",
                new RegisterRequest(email, TestDataFactory.PASSWORD, "Principal audit test"),
                AuthResponse.class);
        assertNotNull(response.getBody());
        return response.getBody().getAccessToken();
    }

    private ResponseEntity<Map> get(String path) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(token);
        return restClient.exchange(baseUrl + path, HttpMethod.GET,
                new HttpEntity<>(headers), Map.class);
    }

    private Map<String, Object> listOk(String query) {
        ResponseEntity<Map> response = get("/api/v1/audit/entries" + query);
        assertEquals(HttpStatus.OK, response.getStatusCode(), String.valueOf(response.getBody()));
        return response.getBody();
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> entries(Map<String, Object> body) {
        return (List<Map<String, Object>>) body.get("entries");
    }

    private static long total(Map<String, Object> body) {
        return ((Number) body.get("totalElements")).longValue();
    }
}
