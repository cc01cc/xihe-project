package com.cc01cc.p.xihe.cp.trigger;

import com.cc01cc.p.xihe.cp.AbstractIntegrationTest;
import com.cc01cc.p.xihe.cp.chat.ApprovalAgentClient;
import com.cc01cc.p.xihe.cp.chat.ApprovalService;
import com.cc01cc.p.xihe.cp.event.TriggerEventPublisher;
import com.cc01cc.p.xihe.cp.event.TriggerJson;
import com.cc01cc.p.xihe.cp.event.TriggerRecords;
import com.cc01cc.p.xihe.cp.event.TriggerTypes;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import tools.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

/**
 * task-1913: one real Spring container, one real PostgreSQL database, one end-to-end decision.
 *
 * <p>The chain is the product one: a durable approval event is written by the real publisher,
 * the real fan-out writes a {@code decision} delivery, the decision worker claims it (the
 * automation round must not), the real {@link GuardDecisionExecutor} reads the grant/profile
 * rows, the real {@link com.cc01cc.p.xihe.cp.chat.DecisionGuardBridge} calls the real
 * {@link ApprovalService#decide}, and the decision record is appended only after the command applied.</p>
 *
 * <p>Only {@link ApprovalAgentClient} is stubbed: it would call the separate Agent process. A
 * "no grant" run pins that the command is never called and the decision record shows a DEFER.</p>
 */
class GuardDecisionFullChainTest extends AbstractIntegrationTest {

    @Autowired private JdbcTemplate jdbc;
    @Autowired private TriggerDeliveryStore deliveries;
    @Autowired private TriggerFanoutService fanout;
    @Autowired private TriggerDeliveryActionService actionService;
    @Autowired private DecisionGuardProfileStore profiles;
    @Autowired private TriggerEventPublisher publisher;
    @Autowired private ApprovalService approvals;
    @MockitoBean private ApprovalAgentClient approvalAgentClient;

    private final AtomicReference<String> relayed = new AtomicReference<>();
    private UUID workspaceId;
    private UUID userId;
    private UUID guardId;
    private UUID sessionId;
    private UUID runId;

    @BeforeEach
    void seedWorld() {
        workspaceId = UUID.randomUUID();
        userId = UUID.randomUUID();
        guardId = UUID.randomUUID();
        sessionId = UUID.randomUUID();
        runId = UUID.randomUUID();
        relayed.set(null);
        when(approvalAgentClient.respond(anyString(), any(Boolean.class), anyString(), any()))
                .thenAnswer(invocation -> {
                    relayed.set(invocation.getArgument(0));
                    return Map.of();
                });
        jdbc.update("INSERT INTO users (id, email, password_hash, username, status)"
                        + " VALUES (?, ?, 'x', ?, 'ACTIVE')",
                userId, "chain-" + userId + "@example.test", "u" + shortUuid(userId));
        jdbc.update("INSERT INTO workspaces (id, name) VALUES (?, ?)", workspaceId, "chain-ws");
        jdbc.update("""
                INSERT INTO agent_principals (id, name, created_by_user_id, agent_owner_user_id,
                                              hooks)
                VALUES (?, 'decision-guard', ?, ?, '{"advisors":[]}'::jsonb)
                """, guardId, userId, userId);
        jdbc.update("""
                INSERT INTO workspace_agents (principal_id, workspace_id, permissions_snapshot,
                                              cap_source)
                VALUES (?, ?, '[]'::jsonb, 'explicit')
                """, guardId, workspaceId);
        jdbc.update("""
                INSERT INTO sessions (id, workspace_id, user_id, title, config_snapshot)
                VALUES (?, ?, ?, 'chain session', '{}'::jsonb)
                """, sessionId, workspaceId, userId);
        jdbc.update("INSERT INTO session_branches (id, session_id) VALUES (?, ?)",
                UUID.randomUUID(), sessionId);
        jdbc.update("""
                INSERT INTO chat_runs (id, session_id, user_id, workspace_id, agent_principal_id,
                                       idempotency_key, request_hash, status, origin, branch_id)
                VALUES (?, ?, ?, ?, ?, ?, 'deadbeef', 'succeeded', 'user_submission',
                        (SELECT id FROM session_branches WHERE session_id = ?))
                """, runId, sessionId, userId, workspaceId, guardId, "chain-" + runId, sessionId);
        jdbc.update("""
                INSERT INTO session_participants (id, session_id, principal_kind, principal_id,
                                                  role, order_index, wake_policy, respond_policy)
                VALUES (?, ?, 'AGENT', ?, 'MEMBER', 10, 'ALL_MESSAGES', 'ALWAYS')
                """, UUID.randomUUID(), sessionId, guardId);
        jdbc.execute("TRUNCATE decision_records, trigger_deliveries, trigger_subscriptions, "
                + "trigger_events CASCADE");
        jdbc.update("DELETE FROM decision_guard_profiles");
    }

    @Test
    void aDelegatedDecisionRunsTheRealBeansAndLandsOneDecisionRecordRow() {
        UUID requestId = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO approval_requests (
                    request_id, run_id, session_id, user_id, workspace_id, tool, action,
                    details, state, expires_at, origin, policy_summary
                ) VALUES (?, ?, ?, ?, ?, 'write_file', 'write', '{}', 'pending', ?, 'cp_gate',
                          '{"effect":"ask","actionClass":"write"}')
                """, requestId, runId, sessionId, userId, workspaceId,
                java.sql.Timestamp.from(Instant.now().plusSeconds(300)));
        UUID grantId = subscribe();
        profile(grantId, "0.95");
        publishApproval(requestId);

        assertFanoutCoversThisEvent(requestId);
        TriggerDeliveryWorker worker = new TriggerDeliveryWorker(
                deliveries, actionService, 30_000L, 20, "chain-worker");
        assertEquals(0, worker.runOnce(), "automation must never claim a decision delivery");
        assertEquals(1, worker.runDecisionOnce());

        assertEquals("approved", jdbc.queryForObject(
                "SELECT state FROM approval_requests WHERE request_id = ?", String.class, requestId));
        org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(5))
                .untilAsserted(() -> assertNotNull(
                        relayed.get(), "the real bridge reached ApprovalService.decide"));
        List<DecisionRecordStore.DecisionRecordRow> rows = new DecisionRecordStore(jdbc).forSubject(
                DecisionGuardRecord.SubjectKind.APPROVAL, requestId.toString());
        assertEquals(1, rows.size());
        assertEquals("allow", rows.getFirst().outcome());
        assertEquals(userId, rows.getFirst().onBehalfOfUserId());
        assertTrue(rows.getFirst().basisRefs().stream()
                .anyMatch(ref -> ref.startsWith("grant:decide_on_behalf:user:")));
    }

    @Test
    void withoutAGrantTheCommandIsNeverCalledAndTheDecisionRecordShowsDefer() {
        UUID requestId = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO approval_requests (
                    request_id, run_id, session_id, user_id, workspace_id, tool, action,
                    details, state, expires_at, origin, policy_summary
                ) VALUES (?, ?, ?, ?, ?, 'write_file', 'write', '{}', 'pending', ?, 'cp_gate',
                          '{"effect":"ask","actionClass":"write"}')
                """, requestId, runId, sessionId, userId, workspaceId,
                java.sql.Timestamp.from(Instant.now().plusSeconds(300)));
        // The no-grant case still needs the durable decision subscription; without it the
        // fan-out has no rule to deliver to and the assertion below would be testing setup,
        // not the guard's defer behaviour.
        subscribe();
        profile(null, "0.99");
        publishApproval(requestId);

        assertFanoutCoversThisEvent(requestId);
        TriggerDeliveryWorker worker = new TriggerDeliveryWorker(
                deliveries, actionService, 30_000L, 20, "chain-worker");
        assertEquals(1, worker.runDecisionOnce());
        assertEquals("pending", jdbc.queryForObject(
                "SELECT state FROM approval_requests WHERE request_id = ?", String.class, requestId));
        assertEquals(null, relayed.get(), "no grant must never reach the domain command");
        List<DecisionRecordStore.DecisionRecordRow> rows = new DecisionRecordStore(jdbc).forSubject(
                DecisionGuardRecord.SubjectKind.APPROVAL, requestId.toString());
        assertEquals(1, rows.size());
        assertEquals("defer", rows.getFirst().outcome());
        assertTrue(rows.getFirst().reason().contains("no_grant"));
    }

    private void publishApproval(UUID requestId) {
        ObjectNode payload = TriggerJson.objectNode(null)
                .put("requestId", requestId.toString())
                .put("runId", runId.toString())
                .put("sessionId", sessionId.toString())
                .put("tool", "write_file")
                .put("actionClass", "write")
                .put("expiresAt", Instant.now().plusSeconds(300).toString())
                .put("subjectKind", "approval")
                .put("subjectId", requestId.toString())
                .put("onBehalfOfUserId", userId.toString())
                .put("subjectUserId", userId.toString())
                .put("outcome", "approve");
        publisher.publishStandalone(new TriggerRecords.EventDraft(
                "approval.requested:" + requestId, TriggerTypes.EventType.APPROVAL_REQUESTED,
                workspaceId, TriggerTypes.SourceKind.APPROVAL, requestId.toString(),
                TriggerTypes.ActorKind.AGENT, guardId.toString(), "approval", requestId.toString(),
                null, TriggerTypes.Visibility.SESSION, Instant.now(), payload, runId.toString(),
                null, null, 0));
    }

    /**
     * The shared class database can still hold another test's event and {@code lockUnfanned}
     * drains in recorded-at order. Drain until this event is marked, then assert exactly one
     * delivery exists for it.
     */
    private void assertFanoutCoversThisEvent(UUID requestId) {
        UUID eventId = jdbc.queryForObject(
                "SELECT id FROM trigger_events WHERE event_key = ?", UUID.class,
                "approval.requested:" + requestId);
        org.junit.jupiter.api.Assertions.assertNotNull(eventId);
        for (int round = 0; round < 20; round++) {
            fanout.fanOutOnce();
            Boolean fanned = jdbc.queryForObject(
                    "SELECT fanout_at IS NOT NULL FROM trigger_events WHERE id = ?",
                    Boolean.class, eventId);
            if (Boolean.TRUE.equals(fanned)) {
                break;
            }
        }
        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM trigger_deliveries WHERE event_id = ?", Integer.class,
                eventId));
    }

    private UUID subscribe() {
        UUID id = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO trigger_subscriptions (
                    id, workspace_id, owner_principal_kind, owner_principal_id, event_type,
                    filter_json, handler_kind, action_kind, action_spec, enabled,
                    enabled_since, revision, created_by_principal_kind, created_by_principal_id
                ) VALUES (?, ?, 'user', ?, 'approval.requested', '{}'::jsonb, 'decision',
                          'decide_on_behalf', '{"advisorKind":"decision-guard"}'::jsonb, TRUE,
                          NOW() - INTERVAL '1 second', 0, 'agent', ?)
                """, id, workspaceId, userId, guardId);
        return id;
    }

    private void profile(UUID grantRef, String confidence) {
        profiles.upsert(userId, guardId, "personal", "{}", new BigDecimal(confidence),
                "read,write", grantRef == null ? null : grantRef.toString(), true);
    }

    private static String shortUuid(UUID value) {
        return value.toString().substring(0, 8);
    }
}
