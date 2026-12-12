package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.integration.TestDatabaseProvider;
import com.cc01cc.p.xihe.cp.support.SessionConfigSnapshotFixtures;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ChatRunSessionLockOrderIntegrationTest {
    private static final String CHAT_RUN_LOCK =
            "select id from chat_runs where id = ? for no key update";
    private static final String SESSION_LOCK =
            "select id from sessions where id = ? for update";
    private static String url;
    private static String user;
    private static String password;
    private static UUID sessionId;
    private static UUID runId;
    @BeforeAll
    static void fixture() throws Exception {
        TestDatabaseProvider.DatabaseRef db = TestDatabaseProvider.migratedDatabase("lockorder2");
        url = db.jdbcUrl();
        user = db.username();
        password = db.password();
        UUID userId = UUID.randomUUID();
        UUID workspaceId = UUID.randomUUID();
        sessionId = UUID.randomUUID();
        runId = UUID.randomUUID();
        UUID branchId = UUID.randomUUID();
        try (Connection c = open(); Statement s = c.createStatement()) {
            s.execute("insert into users (id, email, password_hash, username) values ('" + userId
                    + "', 'lockorder2@example.test', 'x', 'lockorder2')");
            s.execute("insert into workspaces (id, name) values ('" + workspaceId + "', 'lock order 2')");
            s.execute("insert into sessions (id, workspace_id, user_id, config_snapshot) values ('"
                    + sessionId + "', '" + workspaceId + "', '" + userId + "', '"
                    + SessionConfigSnapshotFixtures.minimalJsonLiteral() + "'::jsonb)");
            s.execute("insert into session_branches (id, session_id) values ('" + branchId
                    + "', '" + sessionId + "')");
            s.execute("insert into chat_runs (id, session_id, user_id, workspace_id, idempotency_key,"
                    + " request_hash, status, origin, branch_id) values ('" + runId + "', '" + sessionId + "', '"
                    + userId + "', '" + workspaceId + "', 'lock-order-2', 'hash', 'running', 'user_submission', '"
                    + branchId + "')");
        }
    }
    @Test
    void historicalOrderStillDeadlocks() throws Exception {
        List<String> outcomes = race(
                ChatRunSessionLockOrderIntegrationTest::lockChatRun,
                ChatRunSessionLockOrderIntegrationTest::lockSession,
                ChatRunSessionLockOrderIntegrationTest::lockSession,
                ChatRunSessionLockOrderIntegrationTest::lockChatRun,
                true);
        System.out.println("[lock-order] historical order outcomes = " + outcomes);
        assertTrue(outcomes.stream().anyMatch(o -> o.startsWith("40P01")),
                "expected PostgreSQL deadlock (SQLSTATE 40P01) for the historical orders, got: " + outcomes);
    }
    @Test
    void shippedOrderSerializesWithoutDeadlock() throws Exception {
        List<String> outcomes = race(
                ChatRunSessionLockOrderIntegrationTest::lockSession,
                ChatRunSessionLockOrderIntegrationTest::lockSession,
                ChatRunSessionLockOrderIntegrationTest::lockChatRun,
                ChatRunSessionLockOrderIntegrationTest::lockChatRun,
                false);
        System.out.println("[lock-order] shipped order outcomes = " + outcomes);
        assertFalse(outcomes.stream().anyMatch(o -> o.startsWith("40P01")),
                "shipped lock order must not deadlock, got: " + outcomes);
        assertTrue(outcomes.stream().allMatch("OK"::equals),
                "both halves must finish, got: " + outcomes);
    }
    @Test
    void productionLocksSessionRowsBeforeRunRows() throws IOException {
        String wake = source("chat/service/WakeDispatchService.java");
        int wakeSession = wake.indexOf("sessionRepository.findByIdForUpdate(sessionId)");
        int wakeRun = wake.indexOf("chatRunRepository.findByIdForUpdate(parentRunId)");
        assertTrue(wakeSession >= 0 && wakeRun >= 0,
                "WakeDispatchService must lock the Session row before the parent chat_runs row");
        assertTrue(wakeSession < wakeRun,
                "WakeDispatchService#refuseBrokenChain must lock sessions before chat_runs (task-85)");
        String terminal = source("chat/ChatRunTerminalService.java");
        int spawnChildSession = terminal.indexOf("sessions.findByIdForUpdate(childSessionLocator.getId())");
        int parentRun = terminal.indexOf("chatRuns.findByIdForUpdate(parentRunId)");
        int mainChildSession = terminal.indexOf("sessions.findByIdForUpdate(sessionId)");
        int mainChildRun = terminal.indexOf("chatRuns.findByIdForUpdate(runId)");
        assertTrue(spawnChildSession >= 0 && parentRun >= 0 && mainChildSession >= 0 && mainChildRun >= 0,
                "ChatRunTerminalService must keep both Session locks and both chat_runs locks");
        assertTrue(spawnChildSession < parentRun,
                "spawn branch must lock the child Session before the parent Run (task-85)");
        assertTrue(mainChildSession < mainChildRun,
                "main branch must lock the Session before the Run (task-85)");
    }
    private static String source(String relativePath) throws IOException {
        Path path = Path.of("src/main/java/com/cc01cc/p/xihe/cp", relativePath);
        assertTrue(Files.exists(path),
                "source file not found from the module directory: " + path.toAbsolutePath());
        return Files.readString(path, StandardCharsets.UTF_8);
    }
    private static void lockChatRun(Connection c) throws SQLException {
        try (var ps = c.prepareStatement(CHAT_RUN_LOCK)) {
            ps.setObject(1, runId);
            ps.executeQuery().close();
        }
    }
    private static void lockSession(Connection c) throws SQLException {
        try (var ps = c.prepareStatement(SESSION_LOCK)) {
            ps.setObject(1, sessionId);
            ps.executeQuery().close();
        }
    }
    private interface SqlStep {
        void run(Connection c) throws SQLException;
    }
    private static List<String> race(SqlStep firstA, SqlStep firstB, SqlStep secondA, SqlStep secondB,
                                     boolean barrierBeforeSecond) throws Exception {
        List<String> outcomes = Collections.synchronizedList(new ArrayList<>());
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CyclicBarrier bothHoldFirstLock = new CyclicBarrier(2);
        List<Future<?>> halves = new ArrayList<>();
        for (boolean sideA : new boolean[] {true, false}) {
            halves.add(pool.submit(() -> {
                try (Connection c = open()) {
                    c.setAutoCommit(false);
                    (sideA ? firstA : firstB).run(c);
                    if (barrierBeforeSecond) {
                        bothHoldFirstLock.await(30, TimeUnit.SECONDS);
                    }
                    (sideA ? secondA : secondB).run(c);
                    c.commit();
                    outcomes.add("OK");
                } catch (SQLException failure) {
                    outcomes.add(failure.getSQLState() + " " + String.valueOf(failure.getMessage()).split("\n")[0]);
                } catch (Exception other) {
                    outcomes.add("ERR " + other);
                }
                return null;
            }));
        }
        for (Future<?> half : halves) {
            half.get(120, TimeUnit.SECONDS);
        }
        pool.shutdownNow();
        return outcomes;
    }
    private static Connection open() throws SQLException {
        return DriverManager.getConnection(url, user, password);
    }
}
