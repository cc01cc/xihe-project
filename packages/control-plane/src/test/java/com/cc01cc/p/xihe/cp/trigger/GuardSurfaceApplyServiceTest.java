package com.cc01cc.p.xihe.cp.trigger;

import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.audit.entity.AuditLog;
import com.cc01cc.p.xihe.cp.event.TriggerEventPublisher;
import com.cc01cc.p.xihe.cp.event.TriggerEventStore;
import com.cc01cc.p.xihe.cp.event.TriggerRecords;
import com.cc01cc.p.xihe.cp.event.TriggerTypes;
import com.cc01cc.p.xihe.cp.integration.TestDatabaseProvider;
import com.cc01cc.p.xihe.cp.audit.repository.AuditLogRepository;
import com.cc01cc.p.xihe.cp.workspace.service.WorkspaceService;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * task-1912: the read/revert face of an applied guard-surface narrowing.
 *
 * <p>Real PostgreSQL and the real store/audit path; only workspace access is mocked so this test
 * isolates the guard slice. Asserted: a reverted apply leaves the effective set, and a second
 * revert is a 409 rather than a silent no-op.</p>
 */
class GuardSurfaceApplyServiceTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static TestDatabaseProvider.DatabaseRef database;
    private static JdbcTemplate jdbc;
    private static TriggerDeliveryStore deliveries;
    private static TriggerFanoutService fanout;
    private static GuardSurfaceApplyStore store;

    private static final UUID WORKSPACE = UUID.randomUUID();
    private static final UUID HUMAN = UUID.randomUUID();
    private static final UUID GUARD = UUID.randomUUID();
    private static final UUID SESSION = UUID.randomUUID();
    private static final UUID BRANCH = UUID.randomUUID();
    private static final UUID RUN = UUID.randomUUID();

    @BeforeAll
    static void migrate() {
        database = TestDatabaseProvider.emptyDatabase("task1912revert");
        Flyway.configure()
                .dataSource(database.jdbcUrl(), database.username(), database.password())
                .locations("classpath:db/migration")
                .load()
                .migrate();
        DriverManagerDataSource source = new DriverManagerDataSource(
                database.jdbcUrl(), database.username(), database.password());
        jdbc = new JdbcTemplate(source);
        deliveries = new TriggerDeliveryStore(jdbc);
        store = new GuardSurfaceApplyStore(jdbc);
        DataSourceTransactionManager manager = new DataSourceTransactionManager(source);
        fanout = new TriggerFanoutService(
                new TriggerEventStore(jdbc), deliveries, manager, 100);
        seedWorld();
    }

    @BeforeEach
    void clean() {
        jdbc.execute("TRUNCATE guard_surface_applications, trigger_deliveries, "
                + "trigger_subscriptions, trigger_events CASCADE");
    }

    @Test
    void revertFlipsTheRowAndRemovesItFromTheEffectiveSet() {
        UUID deliveryId = deliveryWithAppliedRow();
        GuardSurfaceApplyService service = new GuardSurfaceApplyService(
                store, accessibleWorkspace(), auditLogger());

        GuardSurfaceApplyService.Reverted reverted = service.revert(
                WORKSPACE, store.forDelivery(deliveryId).orElseThrow().id(), HUMAN,
                "operator rollback");

        assertEquals(GuardSurfaceApplyRecord.STATUS_REVERTED, reverted.record().status());
        assertNotNull(reverted.record().revertedAt());
        assertNotNull(reverted.auditId(), "a revert must leave a durable audit id");
        assertEquals(0, service.appliedForRun(WORKSPACE, RUN, HUMAN, 10).size(),
                "a reverted apply no longer appears in the effective set");
    }

    /** The governance read names the changed fields but never returns the surface values. */
    @Test
    void theReadProjectionCarriesFieldNamesOnlyNeverTheSurfaceBody() {
        deliveryWithAppliedRow();
        GuardSurfaceApplyService service = new GuardSurfaceApplyService(
                store, accessibleWorkspace(), auditLogger());

        List<GuardSurfaceApplyService.ApplicationView> rows =
                service.appliedForRun(WORKSPACE, RUN, HUMAN, 10).stream()
                        .map(GuardSurfaceApplyService.ApplicationView::of).toList();

        assertEquals(1, rows.size());
        assertEquals(List.of("availableTools", "toolMode"), rows.get(0).afterFields());
        assertEquals("tool", rows.get(0).surface());
    }

    @Test
    void aSecondRevertIsAConflictNotASilentNoOp() {
        UUID deliveryId = deliveryWithAppliedRow();
        GuardSurfaceApplyService service = new GuardSurfaceApplyService(
                store, accessibleWorkspace(), auditLogger());
        service.revert(WORKSPACE, store.forDelivery(deliveryId).orElseThrow().id(), HUMAN,
                "first");

        UUID id = store.forDelivery(deliveryId).orElseThrow().id();
        CpApiException conflict = assertThrows(CpApiException.class,
                () -> service.revert(WORKSPACE, id, HUMAN, "second"));
        assertEquals(org.springframework.http.HttpStatus.CONFLICT, conflict.getStatus());
        assertEquals("GUARD_SURFACE_ALREADY_REVERTED", conflict.getCode());
    }

    @Test
    void aCallerWithoutWorkspaceAccessCannotReadOrRevert() {
        UUID deliveryId = deliveryWithAppliedRow();
        WorkspaceService workspaces = mock(WorkspaceService.class);
        doThrow(new CpApiException(org.springframework.http.HttpStatus.NOT_FOUND,
                "WORKSPACE_NOT_FOUND", "workspace not found"))
                .when(workspaces).requireAccessibleWorkspace(any(), any());
        GuardSurfaceApplyService service = new GuardSurfaceApplyService(
                store, workspaces, auditLogger());
        UUID id = store.forDelivery(deliveryId).orElseThrow().id();

        assertThrows(CpApiException.class,
                () -> service.appliedForRun(WORKSPACE, RUN, HUMAN, 10));
        assertThrows(CpApiException.class,
                () -> service.revert(WORKSPACE, id, HUMAN, "unauthorized"));
    }

    private static WorkspaceService accessibleWorkspace() {
        WorkspaceService workspaces = mock(WorkspaceService.class);
        when(workspaces.requireAccessibleWorkspace(any(), any())).thenReturn(null);
        return workspaces;
    }

    private static AuditLogger auditLogger() {
        // A partial anonymous JpaRepository has to implement every abstract finder JpaRepository
        // declares; a mock keeps this test double to the one behaviour it needs (assign an id so
        // recordDurableChange can return it). The audit row's content is asserted separately.
        AuditLogRepository repository = mock(AuditLogRepository.class);
        when(repository.save(any(AuditLog.class))).thenAnswer(invocation -> {
            AuditLog entity = invocation.getArgument(0);
            if (entity.getId() == null) {
                entity.setId(UUID.randomUUID());
            }
            return entity;
        });
        return new AuditLogger(false, repository);
    }

    /** One real event + subscription + delivery, then one applied narrowing row on that delivery. */
    private static UUID deliveryWithAppliedRow() {
        ObjectNode spec = MAPPER.createObjectNode().put("advisorKind", "tool-guard");
        deliveries.insertSubscription(new TriggerRecords.Subscription(
                UUID.randomUUID(), WORKSPACE, "agent", GUARD,
                TriggerTypes.EventType.TOOL_SURFACE_ASSEMBLED, MAPPER.createObjectNode(),
                TriggerTypes.HandlerKind.ADVICE, TriggerTypes.ActionKind.ADVISE, spec,
                true, Instant.now().minusSeconds(1), 0, "agent", GUARD));
        UUID subscriptionId = jdbc.queryForObject(
                "SELECT id FROM trigger_subscriptions LIMIT 1", UUID.class);
        ObjectNode payload = MAPPER.createObjectNode()
                .put("runId", RUN.toString())
                .put("sessionId", SESSION.toString())
                .put("toolMode", "workspace")
                .put("taskSummary", "write a file");
        payload.putArray("availableTools").add("tool:write_file").add("tool:delete_file");
        payload.putArray("allowedTools").add("tool:write_file");
        payload.putArray("callHistory");
        payload.putArray("refs").add("run:" + RUN);
        new TransactionTemplate(new DataSourceTransactionManager(new DriverManagerDataSource(
                database.jdbcUrl(), database.username(), database.password())))
                .executeWithoutResult(status -> new TriggerEventPublisher(new TriggerEventStore(jdbc))
                        .publish(new TriggerRecords.EventDraft(
                                "tool.surface.assembled:" + RUN,
                                TriggerTypes.EventType.TOOL_SURFACE_ASSEMBLED, WORKSPACE,
                                TriggerTypes.SourceKind.TOOL_SURFACE, RUN.toString(),
                                TriggerTypes.ActorKind.AGENT, GUARD.toString(), "run",
                                RUN.toString(), null, TriggerTypes.Visibility.SESSION,
                                Instant.now(), payload, RUN.toString(), null, null, 0)));
        fanout.fanOutOnce();
        UUID deliveryId = jdbc.queryForObject(
                "SELECT id FROM trigger_deliveries LIMIT 1", UUID.class);
        assertNotNull(subscriptionId);
        store.insert(new GuardSurfaceApplyRecord(
                null, WORKSPACE, RUN, SESSION, deliveryId, GUARD,
                "tool-guard", "tool", "tool.surface.assembled",
                List.of("grant:" + GUARD + "@org_unit:" + GUARD),
                MAPPER.createObjectNode().put("toolMode", "workspace")
                        .set("availableTools", MAPPER.createArrayNode()
                                .add("tool:write_file").add("tool:delete_file")),
                MAPPER.createObjectNode().put("toolMode", "workspace")
                        .set("availableTools", MAPPER.createArrayNode().add("tool:write_file")),
                GuardSurfaceApplyRecord.STATUS_APPLIED, "narrow", null, null)).orElseThrow();
        return deliveryId;
    }

    private static void seedWorld() {
        jdbc.update("INSERT INTO users (id, email, password_hash, username, status)"
                + " VALUES (?, ?, 'x', ?, 'ACTIVE')", HUMAN, "revert-" + HUMAN + "@example.test",
                "revert-" + HUMAN.toString().substring(0, 8));
        jdbc.update("INSERT INTO workspaces (id, name) VALUES (?, 'task1912revert')",
                WORKSPACE);
        jdbc.update("""
                INSERT INTO agent_principals (id, name, created_by_user_id, agent_owner_user_id,
                                              hooks)
                VALUES (?, 'tool-guard', ?, ?, '{"advisors":[]}'::jsonb)
                """, GUARD, HUMAN, HUMAN);
        jdbc.update("""
                INSERT INTO sessions (id, workspace_id, user_id, title, config_snapshot)
                VALUES (?, ?, ?, 'task-1912-revert', '{}'::jsonb)
                """, SESSION, WORKSPACE, HUMAN);
        jdbc.update("INSERT INTO session_branches (id, session_id) VALUES (?, ?)",
                BRANCH, SESSION);
        jdbc.update("""
                INSERT INTO chat_runs (id, session_id, user_id, workspace_id, idempotency_key,
                                       request_hash, status, origin, branch_id)
                VALUES (?, ?, ?, ?, ?, 'deadbeef', 'succeeded', 'user_submission', ?)
                """, RUN, SESSION, HUMAN, WORKSPACE, "revert-" + RUN, BRANCH);
    }
}
