package com.cc01cc.p.xihe.cp.support;

import com.cc01cc.p.xihe.cp.integration.TestDatabaseProvider;
import org.junit.jupiter.api.Test;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SeedSnapshotGuardTest {
    private static final AtomicInteger SEQUENCE = new AtomicInteger();
    private static String uniqueName(String prefix) {
        return prefix + "_" + SEQUENCE.incrementAndGet();
    }
    @Test
    void duplicateCreateFailsImmediatelyInsteadOfSpendingTheFiveSecondBudget() {
        String source = TestDatabaseProvider.migratedDatabase("guard-src").databaseName();
        String target = uniqueName("xihe_t_guard_dup");
        TestDatabaseProvider.snapshotOf(source, target);
        long startedAt = System.nanoTime();
        IllegalStateException failure = assertThrows(IllegalStateException.class,
                () -> TestDatabaseProvider.snapshotOf(source, target));
        long elapsedMs = Duration.ofNanos(System.nanoTime() - startedAt).toMillis();
        assertTrue(failure.getMessage().contains(target),
                "the refusal must name the database, got: " + failure.getMessage());
        assertTrue(failure.getMessage().contains("42P04"),
                "the refusal must carry the SQLState, got: " + failure.getMessage());
        assertTrue(elapsedMs < 3000,
                "duplicate create took " + elapsedMs + " ms — it must fail immediately,"
                        + " not retry for the 5 s TEMPLATE-session budget");
    }
    @Test
    void theExistingDatabaseIsNotTouchedWhenTheDuplicateIsRefused() throws SQLException {
        TestDatabaseProvider.DatabaseRef source =
                TestDatabaseProvider.migratedDatabase("guard-src-marked");
        String target = uniqueName("xihe_t_guard_marked");
        TestDatabaseProvider.DatabaseRef created =
                TestDatabaseProvider.snapshotOf(source.databaseName(), target);
        try (Connection connection = open(created);
             Statement statement = connection.createStatement()) {
            statement.execute("create table guard_marker(value int)");
            statement.execute("insert into guard_marker values (42)");
        }
        assertThrows(IllegalStateException.class,
                () -> TestDatabaseProvider.snapshotOf(source.databaseName(), target));
        assertEquals(42, scalar(created, "select value from guard_marker"),
                "the pre-existing database must keep its rows after the refused duplicate create");
    }
    @Test
    void contentVerificationRefusesAnEmptyDatabase() {
        String empty = TestDatabaseProvider.emptyDatabase("guard-empty").databaseName();
        IllegalStateException failure = assertThrows(IllegalStateException.class,
                () -> TestDatabaseProvider.verifySeedSnapshotContent(empty));
        assertTrue(failure.getMessage().contains("not at the template head"),
                "an unmigrated database must be refused as 'not at the template head', got: "
                        + failure.getMessage());
    }
    @Test
    void contentVerificationRefusesAMigratedButUnseededDatabase() {
        String migrated = TestDatabaseProvider.templateClone("guard-unseeded").databaseName();
        IllegalStateException failure = assertThrows(IllegalStateException.class,
                () -> TestDatabaseProvider.verifySeedSnapshotContent(migrated));
        assertTrue(failure.getMessage().contains("lacks the startup seeds"),
                "a migrated-but-unseeded database must be refused for missing seeds, got: "
                        + failure.getMessage());
    }
    private static Connection open(TestDatabaseProvider.DatabaseRef database) throws SQLException {
        return DriverManager.getConnection(database.jdbcUrl(), database.username(), database.password());
    }
    private static int scalar(TestDatabaseProvider.DatabaseRef database, String sql) throws SQLException {
        try (Connection connection = open(database);
             Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery(sql)) {
            rows.next();
            return rows.getInt(1);
        }
    }
}
