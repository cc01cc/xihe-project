package com.cc01cc.p.xihe.cp.trigger;

import com.cc01cc.p.xihe.cp.event.TriggerJson;
import com.cc01cc.p.xihe.cp.event.TriggerRecords;
import com.cc01cc.p.xihe.cp.event.TriggerTypes;
import com.cc01cc.p.xihe.cp.integration.TestDatabaseProvider;
import tools.jackson.databind.node.ObjectNode;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * task-1913 directed lane: V274 schema, the profile/decision-record stores and the executor/answerer
 * matrix against real PostgreSQL.
 *
 * <p>The migration is applied on a real database so the V274 CHECK constraints and the
 * {@code basis_refs} JSON column are exercised; the executor is driven with hand-built
 * {@link TriggerRecords.DeliveryContext} rows whose facts are server-derived.</p>
 */
class DecisionGuardPostgresTest {

    private static final UUID WORKSPACE = UUID.randomUUID();
    private static final UUID USER = UUID.randomUUID();
    private static final UUID OTHER_USER = UUID.randomUUID();
    private static final UUID GUARD = UUID.randomUUID();
    private static JdbcTemplate jdbc;

    @BeforeAll
    static void migrate() {
        TestDatabaseProvider.DatabaseRef database =
                TestDatabaseProvider.emptyDatabase("task1913");
        Flyway.configure()
                .dataSource(database.jdbcUrl(), database.username(), database.password())
                .locations("classpath:db/migration")
                .target("273")
                .load()
                .migrate();
        try (java.sql.Connection connection = java.sql.DriverManager.getConnection(
                database.jdbcUrl(), database.username(), database.password());
             java.sql.Statement statement = connection.createStatement()) {
            statement.execute(new String(java.nio.file.Files.readAllBytes(
                    java.nio.file.Path.of(
                            "H:/zeogit/one/A03-xihe/packages/control-plane/src/main/resources/"
                                    + "db/migration/V274__task1913_decision_guard.sql")),
                    java.nio.charset.StandardCharsets.UTF_8));
        } catch (java.io.IOException | java.sql.SQLException failure) {
            throw new IllegalStateException("V274 could not be applied", failure);
        }
        jdbc = new JdbcTemplate(new DriverManagerDataSource(
                database.jdbcUrl(), database.username(), database.password()));
        jdbc.update("INSERT INTO workspaces (id, name) VALUES (?, 'task-1913')", WORKSPACE);
        for (UUID user : List.of(USER, OTHER_USER)) {
            jdbc.update("INSERT INTO users (id, email, password_hash, username, status)"
                            + " VALUES (?, ?, 'x', ?, 'ACTIVE')",
                    user, user + "@example.test", shortName(user));
        }
        jdbc.update("INSERT INTO agent_principals ("
                        + "id, name, created_by_user_id, agent_owner_user_id, hooks)"
                        + " VALUES (?, 'decision-guard', ?, ?, NULL)",
                GUARD, USER, USER);
    }

    @Test
    void schemaCarriesBothTablesAndTheClosedOutcomeVocabulary() {
        assertEquals(2, jdbc.queryForObject("""
                SELECT count(*) FROM information_schema.tables
                WHERE table_schema = 'public'
                  AND table_name IN ('decision_guard_profiles', 'decision_ledger')
                """, Integer.class));
        assertThrows(org.springframework.dao.DataIntegrityViolationException.class, () ->
                jdbc.update("""
                        INSERT INTO decision_ledger (
                            principal_id, on_behalf_of_user_id, subject_kind, subject_id,
                            outcome, confidence, reversible, basis_refs, reason
                        ) VALUES (?, ?, 'approval', 'x', 'approve', 0.9, TRUE, '[]'::jsonb, 'r')
                        """, GUARD, USER));
        assertThrows(org.springframework.dao.DataIntegrityViolationException.class, () ->
                jdbc.update("""
                        INSERT INTO decision_guard_profiles (
                            owner_user_id, principal_id, scope, confidence, enabled
                        ) VALUES (?, ?, 'workspace', 0.9, TRUE)
                        """, USER, GUARD));
    }

    @Test
    void profileStoreUpsertsAndOnlyEnabledProfilesCount() {
        DecisionGuardProfileStore profiles = new DecisionGuardProfileStore(jdbc);
        UUID owner = UUID.randomUUID();
        seedUser(owner);
        UUID guard = UUID.randomUUID();
        jdbc.update("INSERT INTO agent_principals ("
                        + "id, name, created_by_user_id, agent_owner_user_id, hooks)"
                        + " VALUES (?, 'guard-2', ?, ?, NULL)", guard, owner, owner);

        DecisionGuardProfileStore.ProfileRow disabled = profiles.upsert(owner, guard, "personal",
                "{}", new BigDecimal("0.90"), "read,write", null, false);
        assertEquals(false, disabled.enabled());
        assertEquals(null, profiles.enabledProfileFor(guard, owner));

        DecisionGuardProfileStore.ProfileRow enabled = profiles.upsert(owner, guard, "personal",
                "{}", new BigDecimal("0.95"), "read,write", "grant-1", true);
        assertEquals(true, enabled.enabled());
        assertEquals(0.95, enabled.confidenceValue());
        assertEquals("read,write", enabled.delegateActionClasses());
        assertNotNull(profiles.enabledProfileFor(guard, owner));
    }

    @Test
    void grantReaderOnlyReturnsTheUsersOwnEnabledDecisionSubscription() {
        DecisionGuardGrantReader grants = new DecisionGuardGrantReader(jdbc);
        UUID caller = UUID.randomUUID();
        seedUser(caller);
        UUID guard = UUID.randomUUID();
        jdbc.update("INSERT INTO agent_principals ("
                        + "id, name, created_by_user_id, agent_owner_user_id, hooks)"
                        + " VALUES (?, 'guard-3', ?, ?, NULL)", guard, caller, caller);
        UUID enabled = insertSubscription(caller, guard, true);
        profileWithGrant(caller, guard, enabled.toString());

        assertTrue(grants.grantFor(guard, TriggerTypes.EventType.APPROVAL_REQUESTED, WORKSPACE,
                caller).isPresent());
        assertEquals(enabled.toString(),
                grants.grantFor(guard, TriggerTypes.EventType.APPROVAL_REQUESTED, WORKSPACE,
                        caller).orElseThrow().subscriptionId());
        assertFalse(grants.grantFor(guard, TriggerTypes.EventType.USER_QUESTION_ASKED, WORKSPACE,
                caller).isPresent(), "a different event is a different grant");
        assertFalse(grants.grantFor(guard, TriggerTypes.EventType.APPROVAL_REQUESTED, WORKSPACE,
                OTHER_USER).isPresent(), "another user has no grant");

        jdbc.update("UPDATE trigger_subscriptions SET enabled = FALSE WHERE id = ?", enabled);
        assertFalse(grants.grantFor(guard, TriggerTypes.EventType.APPROVAL_REQUESTED, WORKSPACE,
                caller).isPresent(), "a disabled subscription is no grant");

        jdbc.update("UPDATE trigger_subscriptions SET enabled = TRUE WHERE id = ?", enabled);
        jdbc.update("UPDATE decision_guard_profiles SET enabled = FALSE WHERE owner_user_id = ?"
                + " AND principal_id = ?", caller, guard);
        assertFalse(grants.grantFor(guard, TriggerTypes.EventType.APPROVAL_REQUESTED, WORKSPACE,
                caller).isPresent(), "a disabled profile is no grant");
    }

    @Test
    void decisionRecordAppendsEveryOutcomeWithItsBasisAndRejectsOverLongValues() {
        DecisionLedgerStore ledger = new DecisionLedgerStore(jdbc);
        UUID principal = UUID.randomUUID();
        UUID represented = UUID.randomUUID();
        seedUser(represented);

        DecisionGuardRecord.Decision allow = DecisionGuardRecord.Decision.allow(
                represented.toString(), 0.9, List.of("grant:user", "policy:v1"), "ok");
        DecisionLedgerStore.LedgerRow row = ledger.append(principal, represented,
                DecisionGuardRecord.SubjectKind.APPROVAL, "req-1", allow);
        assertEquals("allow", row.outcome());
        assertEquals(represented, row.onBehalfOfUserId());
        assertEquals(List.of("grant:user", "policy:v1"), row.basisRefs());
        assertEquals(true, row.reversible());
        assertEquals(0.9, row.confidenceValue());

        ledger.append(principal, represented, DecisionGuardRecord.SubjectKind.APPROVAL, "req-1",
                DecisionGuardRecord.Decision.defer(represented.toString(), 0.2, List.of(), "no"));
        assertEquals(2, ledger.forSubject(DecisionGuardRecord.SubjectKind.APPROVAL, "req-1").size());
        assertThrows(org.springframework.dao.DataIntegrityViolationException.class, () ->
                jdbc.update("""
                        INSERT INTO decision_ledger (
                            principal_id, on_behalf_of_user_id, subject_kind, subject_id,
                            outcome, confidence, reversible, basis_refs, reason
                        ) VALUES (?, ?, 'approval', ?, 'allow', 1.5, TRUE, '[]'::jsonb, 'r')
                        """, principal, represented, "req-2"));
    }

    @Test
    void executorDefersWithoutGrantAndNeverCallsTheCommand() {
        AtomicInteger calls = new AtomicInteger();
        GuardDecisionExecutor executor = executor(port(calls, true));

        TriggerActionExecutor.ActionOutcome outcome = executor.execute(context(
                TriggerTypes.EventType.APPROVAL_REQUESTED, USER, "approve", "delete",
                "req-2", USER, USER, GUARD));
        assertEquals(TriggerActionExecutor.Outcome.SUCCEEDED, outcome.outcome());
        assertTrue(outcome.resultRef().startsWith("decision:ask"));
        assertEquals(0, calls.get(), "no grant must never invoke the domain command");
    }

    @Test
    void executorRecordsAGrantedLowRiskAllowAndInvokesTheCommand() {
        UUID caller = UUID.randomUUID();
        seedUser(caller);
        UUID guard = UUID.randomUUID();
        jdbc.update("INSERT INTO agent_principals ("
                        + "id, name, created_by_user_id, agent_owner_user_id, hooks)"
                        + " VALUES (?, 'guard-4', ?, ?, NULL)", guard, caller, caller);
        UUID grant = insertSubscription(caller, guard, true);
        profileWithGrant(caller, guard, grant.toString());
        assertTrue(new DecisionGuardGrantReader(jdbc)
                        .grantFor(guard, TriggerTypes.EventType.APPROVAL_REQUESTED, WORKSPACE,
                                caller).isPresent(),
                "fixture precondition: the grant must resolve before the executor runs");
        assertNotNull(new DecisionGuardProfileStore(jdbc).enabledProfileFor(guard, caller),
                "fixture precondition: the profile must be enabled");

        AtomicInteger calls = new AtomicInteger();
        GuardDecisionExecutor executor = executor(port(calls, true));

        TriggerActionExecutor.ActionOutcome outcome = executor.execute(context(
                TriggerTypes.EventType.APPROVAL_REQUESTED, caller, "approve", "write",
                "req-3", caller, caller, guard));
        assertEquals("decision:decided:approval:req-3", outcome.resultRef());
        assertEquals(1, calls.get());
        List<DecisionLedgerStore.LedgerRow> rows = new DecisionLedgerStore(jdbc)
                .forSubject(DecisionGuardRecord.SubjectKind.APPROVAL, "req-3");
        assertEquals(1, rows.size());
        assertEquals("allow", rows.getFirst().outcome());
        assertEquals(caller, rows.getFirst().onBehalfOfUserId());
        assertTrue(rows.getFirst().basisRefs().stream()
                .anyMatch(ref -> ref.startsWith("grant:decide_on_behalf:user:")));
    }

    @Test
    void aFailingDomainCommandFallsBackToAskAndRecordsADeferral() {
        UUID caller = UUID.randomUUID();
        seedUser(caller);
        UUID guard = UUID.randomUUID();
        jdbc.update("INSERT INTO agent_principals ("
                        + "id, name, created_by_user_id, agent_owner_user_id, hooks)"
                        + " VALUES (?, 'guard-5', ?, ?, NULL)", guard, caller, caller);
        UUID grant = insertSubscription(caller, guard, true);
        profileWithGrant(caller, guard, grant.toString());

        AtomicInteger calls = new AtomicInteger();
        GuardDecisionExecutor executor = executor(port(calls, false));

        TriggerActionExecutor.ActionOutcome outcome = executor.execute(context(
                TriggerTypes.EventType.APPROVAL_REQUESTED, caller, "approve", "write",
                "req-4", caller, caller, guard));
        assertEquals("decision:ask", outcome.resultRef());
        assertEquals(1, calls.get());
        List<DecisionLedgerStore.LedgerRow> rows = new DecisionLedgerStore(jdbc)
                .forSubject(DecisionGuardRecord.SubjectKind.APPROVAL, "req-4");
        assertEquals(1, rows.size());
        assertEquals("defer", rows.getFirst().outcome());
        assertTrue(rows.getFirst().reason().contains("command_not_applied"));
    }

    @Test
    void anExpiredLeaseSettlesAsAskBeforeAnyLookup() {
        AtomicInteger calls = new AtomicInteger();
        GuardDecisionExecutor executor = executor(port(calls, true));
        TriggerRecords.DeliveryContext expired = new TriggerRecords.DeliveryContext(
                context(TriggerTypes.EventType.APPROVAL_REQUESTED, USER, "approve", "write",
                        "req-5", USER, USER, GUARD).claim(),
                context(TriggerTypes.EventType.APPROVAL_REQUESTED, USER, "approve", "write",
                        "req-5", USER, USER, GUARD).event(),
                context(TriggerTypes.EventType.APPROVAL_REQUESTED, USER, "approve", "write",
                        "req-5", USER, USER, GUARD).subscription(),
                Instant.now().minusSeconds(5));
        assertEquals("decision:ask", executor.execute(expired).resultRef());
        assertEquals(0, calls.get());
    }

    @Test
    void aCrossUserOrOutOfScopeAskDefersAndNeverApplies() {
        UUID caller = UUID.randomUUID();
        seedUser(caller);
        UUID guard = UUID.randomUUID();
        jdbc.update("INSERT INTO agent_principals ("
                        + "id, name, created_by_user_id, agent_owner_user_id, hooks)"
                        + " VALUES (?, 'guard-6', ?, ?, NULL)", guard, caller, caller);
        UUID grant = insertSubscription(caller, guard, true);
        profileWithGrant(caller, guard, grant.toString());
        AtomicInteger calls = new AtomicInteger();

        // The subject user is somebody else even though the represented user is the owner.
        executor(port(calls, true)).execute(context(
                TriggerTypes.EventType.APPROVAL_REQUESTED, caller, "approve", "write",
                "req-6", OTHER_USER, OTHER_USER, guard));
        assertEquals(0, calls.get(), "cross-user must never reach the domain command");
        assertEquals("defer", new DecisionLedgerStore(jdbc)
                .forSubject(DecisionGuardRecord.SubjectKind.APPROVAL, "req-6")
                .getFirst().outcome());

        // Out of scope: exec is not in the user's delegated read/write set.
        executor(port(calls, true)).execute(context(
                TriggerTypes.EventType.APPROVAL_REQUESTED, caller, "approve", "exec",
                "req-7", caller, caller, guard));
        assertEquals(0, calls.get(), "out-of-scope must never reach the domain command");
        assertTrue(new DecisionLedgerStore(jdbc)
                .forSubject(DecisionGuardRecord.SubjectKind.APPROVAL, "req-7")
                .getFirst().reason().contains("out_of_scope"));
    }

    @Test
    void aThrownEvaluationStillRecordsADeferralAndSettlesAsAsk() {
        AtomicInteger calls = new AtomicInteger();
        DecisionGuardPort exploding = new DecisionGuardPort() {
            @Override
            public DecisionGuardRecord.Decision evaluate(DecisionGuardAsk ask) {
                throw new IllegalStateException("boom");
            }

            @Override
            public boolean apply(DecisionGuardAsk ask, DecisionGuardRecord.Outcome outcome) {
                calls.incrementAndGet();
                return true;
            }
        };
        assertEquals("decision:ask", executor(exploding).execute(context(
                TriggerTypes.EventType.APPROVAL_REQUESTED, USER, "approve", "write",
                "req-8", USER, USER, GUARD)).resultRef());
        assertEquals(0, calls.get(), "an exception must never apply a decision");
        assertEquals("defer", new DecisionLedgerStore(jdbc)
                .forSubject(DecisionGuardRecord.SubjectKind.APPROVAL, "req-8")
                .getFirst().outcome());
    }

    private static GuardDecisionExecutor executor(DecisionGuardPort guard) {
        return new GuardDecisionExecutor(new DecisionLedgerStore(jdbc), guard);
    }

    private static void seedUser(UUID id) {
        jdbc.update("INSERT INTO users (id, email, password_hash, username, status)"
                        + " VALUES (?, ?, 'x', ?, 'ACTIVE')",
                id, id + "@example.test", shortName(id));
    }

    /** {@code users.username} is varchar(32); a UUID is 36 characters. */
    private static String shortName(UUID id) {
        return "u" + id.toString().substring(0, 24);
    }

    private static void profileWithGrant(UUID owner, UUID guard, String grantRef) {
        new DecisionGuardProfileStore(jdbc).upsert(owner, guard, "personal", "{}",
                new BigDecimal("0.95"), "read,write", grantRef, true);
    }

    /** The user-owned decision subscription; {@code guard} creators the row (created_by). */
    private static UUID insertSubscription(UUID owner, UUID guard, boolean enabled) {
        UUID id = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO trigger_subscriptions (
                    id, workspace_id, owner_principal_kind, owner_principal_id, event_type,
                    filter_json, handler_kind, action_kind, action_spec, enabled, revision,
                    created_by_principal_kind, created_by_principal_id
                ) VALUES (?, ?, 'user', ?, 'approval.requested', '{}'::jsonb, 'decision',
                          'decide_on_behalf', '{"advisorKind":"decision-guard"}'::jsonb, ?, 0,
                          'agent', ?)
                """, id, WORKSPACE, owner, enabled, guard);
        return id;
    }

    /**
     * A real-stores port with a counting fake {@code apply}: it exercises the executor's
     * orchestration and the actual grant/profile/decision-record SQL, while keeping the chat-side
     * command out of this slice.
     */
    private static DecisionGuardPort port(AtomicInteger calls, boolean applyResult) {
        DecisionGuardGrantReader grants = new DecisionGuardGrantReader(jdbc);
        DecisionGuardProfileStore profiles = new DecisionGuardProfileStore(jdbc);
        return new DecisionGuardPort() {
            @Override
            public DecisionGuardRecord.Decision evaluate(DecisionGuardAsk ask) {
                DecisionGuardGrant grant = grants
                        .grantFor(ask.guardPrincipalId(), ask.eventType(), ask.workspaceId(),
                                ask.representedUserId()).orElse(null);
                DecisionGuardProfileStore.ProfileRow profile = profiles
                        .enabledProfileFor(ask.guardPrincipalId(), ask.representedUserId());
                java.util.List<String> basis = new java.util.ArrayList<>();
                if (grant != null) {
                    basis.add(grant.basisRef());
                }
                if (profile != null) {
                    basis.add("profile:" + profile.id());
                }
                basis.add("policy:decision_guard.v1");
                return DecisionGuardPolicy.evaluate(new DecisionGuardPolicy.Facts(
                        ask.representedUserId().toString(), ask.subjectUserId(),
                        ask.actionClass(), ask.tool(), grant != null, profile != null,
                        profile == null ? 0.0 : profile.confidenceValue(),
                        DecisionGuardPolicy.DEFAULT_MIN_CONFIDENCE,
                        profile == null ? java.util.List.of()
                                : profile.allowedActionClasses().stream().toList(),
                        java.util.List.of(), basis)).decision();
            }

            @Override
            public boolean apply(DecisionGuardAsk ask, DecisionGuardRecord.Outcome outcome) {
                calls.incrementAndGet();
                return applyResult;
            }
        };
    }

    private static TriggerRecords.DeliveryContext context(TriggerTypes.EventType eventType,
                                                           UUID onBehalf, String outcome,
                                                           String actionClass, String subjectId,
                                                           UUID subjectUserId,
                                                           UUID representedUserId,
                                                           UUID guardPrincipal) {
        ObjectNode payload = TriggerJson.objectNode(null)
                .put("subjectKind", eventType == TriggerTypes.EventType.USER_QUESTION_ASKED
                        ? "user_question" : "approval")
                .put("subjectId", subjectId)
                .put("onBehalfOfUserId", onBehalf.toString())
                .put("subjectUserId", subjectUserId.toString())
                .put("actionClass", actionClass)
                .put("outcome", outcome)
                .put("reason", "test");
        TriggerRecords.DeliveryClaim claim = new TriggerRecords.DeliveryClaim(
                UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), 1, "worker");
        TriggerRecords.EventFact event = new TriggerRecords.EventFact(
                UUID.randomUUID(), "event-" + claim.id(), eventType, WORKSPACE,
                eventType.sourceKind(), subjectId, TriggerTypes.ActorKind.AGENT,
                guardPrincipal.toString(), "approval", subjectId, 1L, eventType.visibility(),
                Instant.now(), Instant.now(), payload, null, null, null, 0);
        ObjectNode spec = TriggerJson.objectNode(null).put("advisorKind", "decision-guard");
        TriggerRecords.Subscription subscription = new TriggerRecords.Subscription(
                UUID.randomUUID(), WORKSPACE, "user", onBehalf, eventType,
                TriggerJson.objectNode(null), TriggerTypes.requiredHandler(
                        TriggerTypes.ActionKind.DECIDE_ON_BEHALF),
                TriggerTypes.ActionKind.DECIDE_ON_BEHALF, spec, true, Instant.now(), 0,
                "agent", guardPrincipal);
        return new TriggerRecords.DeliveryContext(claim, event, subscription,
                Instant.now().plusSeconds(30));
    }
}
