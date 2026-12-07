package com.cc01cc.p.xihe.cp.context;

import com.cc01cc.p.xihe.cp.integration.TestDatabaseProvider;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationVersion;
import org.flywaydb.core.api.configuration.FluentConfiguration;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * task-2090 (V288): context source hashes must be keyed by the declared root.
 *
 * <p>The old table only knew {@code (workspace_id, source_key)}. That shape cannot
 * distinguish two declared roots, so V288 clears the rebuildable cache and installs
 * the real {@code root_id} column plus the three-column uniqueness key. The H2 lane
 * cannot prove Flyway/PostgreSQL constraint behavior; this class does.</p>
 */
class ContextSourceHashRootMigrationPostgresTest {

    private static final UUID WORKSPACE = UUID.randomUUID();
    private static final UUID ROOT_A = UUID.randomUUID();
    private static final UUID ROOT_B = UUID.randomUUID();

    private static TestDatabaseProvider.DatabaseRef database;
    private static Connection connection;
    private static int legacyRowsAfterUpgrade;

    @BeforeAll
    static void migrateToV287SeedLegacyRowAndUpgrade() throws SQLException {
        database = TestDatabaseProvider.emptyDatabase("task2090_context_hash");
        flyway(database).target(MigrationVersion.fromVersion("287")).load().migrate();
        connection = DriverManager.getConnection(
                database.jdbcUrl(), database.username(), database.password());

        execute("INSERT INTO workspaces (id, name)"
                + " VALUES ('" + WORKSPACE + "', 'task2090-context')");
        execute("INSERT INTO context_source_hashes (id, workspace_id, source_key, hash)"
                + " VALUES ('" + UUID.randomUUID() + "', '" + WORKSPACE + "', 'AGENTS.md', 'legacy-hash')");

        flyway(database).load().migrate();
        legacyRowsAfterUpgrade = scalarInt("SELECT count(*) FROM context_source_hashes");
    }

    @AfterAll
    static void closeConnection() throws SQLException {
        if (connection != null) {
            connection.close();
        }
    }

    @BeforeEach
    void clearCacheRows() throws SQLException {
        execute("DELETE FROM context_source_hashes");
    }

    @Test
    void legacyWorkspaceScopedCacheIsCleared() {
        assertEquals(0, legacyRowsAfterUpgrade);
    }

    @Test
    void sameSourceKeyCanBelongToTwoDeclaredRoots() throws SQLException {
        insertHash(ROOT_A, "root-a-hash");
        insertHash(ROOT_B, "root-b-hash");

        assertEquals(2, scalarInt("SELECT count(*) FROM context_source_hashes"));
        assertEquals("root-a-hash", scalarString(
                "SELECT hash FROM context_source_hashes WHERE root_id = '" + ROOT_A + "'"));
        assertEquals("root-b-hash", scalarString(
                "SELECT hash FROM context_source_hashes WHERE root_id = '" + ROOT_B + "'"));
    }

    @Test
    void duplicateWorkspaceRootSourceKeyAndNullRootAreRejected() throws SQLException {
        insertHash(ROOT_A, "first");
        assertThrows(SQLException.class, () -> insertHash(ROOT_A, "duplicate"));
        assertThrows(SQLException.class, () -> execute(
                "INSERT INTO context_source_hashes (id, workspace_id, root_id, source_key, hash)"
                        + " VALUES ('" + UUID.randomUUID() + "', '" + WORKSPACE
                        + "', NULL, 'AGENTS.md', 'null-root')"));
    }

    @Test
    void uniquenessKeyIncludesRootId() throws SQLException {
        assertEquals("workspace_id,root_id,source_key", scalarString(
                "SELECT string_agg(column_name, ',' ORDER BY ordinal_position)"
                        + " FROM information_schema.key_column_usage"
                        + " WHERE table_name = 'context_source_hashes'"
                        + " AND constraint_name = 'uq_context_source_hashes_workspace_root_source'"));
    }

    private static void insertHash(UUID rootId, String hash) throws SQLException {
        execute("INSERT INTO context_source_hashes"
                + " (id, workspace_id, root_id, source_key, hash)"
                + " VALUES ('" + UUID.randomUUID() + "', '" + WORKSPACE + "', '"
                + rootId + "', 'AGENTS.md', '" + hash + "')");
    }

    private static FluentConfiguration flyway(TestDatabaseProvider.DatabaseRef target) {
        return Flyway.configure()
                .dataSource(target.jdbcUrl(), target.username(), target.password())
                .locations("classpath:db/migration");
    }

    private static void execute(String sql) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    private static int scalarInt(String sql) throws SQLException {
        try (Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery(sql)) {
            rows.next();
            return rows.getInt(1);
        }
    }

    private static String scalarString(String sql) throws SQLException {
        try (Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery(sql)) {
            rows.next();
            return rows.getString(1);
        }
    }
}
