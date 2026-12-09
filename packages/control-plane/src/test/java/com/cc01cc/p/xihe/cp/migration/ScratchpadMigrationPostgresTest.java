package com.cc01cc.p.xihe.cp.migration;

import com.cc01cc.p.xihe.cp.support.TestContainerLabels;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationVersion;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * task-2205 (V294): a single old notebook becomes the owner's default notebook without losing
 * its body, revision or TTL, and the old document columns are removed from the container.
 */
@Testcontainers
class ScratchpadMigrationPostgresTest {

    @Container
    static PostgreSQLContainer postgres = new PostgreSQLContainer("pgvector/pgvector:pg17")
            .withDatabaseName("xihe_cp_v294")
            .withUsername("test")
            .withPassword("test")
            .withLabels(TestContainerLabels.runId());

    private static final UUID HUMAN = UUID.randomUUID();
    private static final UUID OTHER = UUID.randomUUID();
    private static final String HUMAN_BODY = "human-body-v294";
    private static final String OTHER_BODY = "other-body-v294";
    private static final UUID HUMAN_NOTEBOOK = UUID.randomUUID();
    private static final UUID OTHER_NOTEBOOK = UUID.randomUUID();

    private static String upgradeUrl;
    private static String appRole;
    private static String appPassword;

    @BeforeAll
    static void migrateToV293AndSeedSingleNotebooks() throws SQLException {
        String adminUrl = postgres.getJdbcUrl();
        String upgradeDb = "xihe_cp_v294_upgrade";
        try (Connection admin = DriverManager.getConnection(
                adminUrl, postgres.getUsername(), postgres.getPassword());
             Statement statement = admin.createStatement()) {
            statement.executeUpdate("DROP DATABASE IF EXISTS " + upgradeDb);
            statement.executeUpdate("CREATE DATABASE " + upgradeDb);
        }
        upgradeUrl = adminUrl.replace("/" + postgres.getDatabaseName(), "/" + upgradeDb);
        Flyway.configure().dataSource(upgradeUrl, postgres.getUsername(), postgres.getPassword())
                .locations("classpath:db/migration")
                .target(MigrationVersion.fromVersion("293"))
                .load().migrate();

        try (Connection c = DriverManager.getConnection(
                upgradeUrl, postgres.getUsername(), postgres.getPassword())) {
            insertUser(c, HUMAN, "v294-human@test.local");
            insertUser(c, OTHER, "v294-other@test.local");
            insertOldNotebook(c, HUMAN_NOTEBOOK, HUMAN_BODY, 4, "7 days", "NULL");
            insertOldNotebook(c, OTHER_NOTEBOOK, OTHER_BODY, 2, "-1 day", "NULL", OTHER);
            execute(c, "UPDATE scratchpad_notebooks SET deleted_at = now() - interval '1 day'"
                    + " WHERE id = '" + OTHER_NOTEBOOK + "'");
        }

        appRole = "scratchpad_v294_" + UUID.randomUUID().toString().replace("-", "").substring(0, 10);
        appPassword = "scratchpad_v294_" + UUID.randomUUID().toString().replace("-", "");
        try (Connection admin = DriverManager.getConnection(
                upgradeUrl, postgres.getUsername(), postgres.getPassword());
             Statement statement = admin.createStatement()) {
            statement.execute("CREATE ROLE \"" + appRole + "\" LOGIN PASSWORD '" + appPassword
                    + "' NOSUPERUSER NOBYPASSRLS NOCREATEDB NOCREATEROLE");
            statement.execute("GRANT USAGE ON SCHEMA public TO \"" + appRole + "\"");
        }

        Flyway.configure().dataSource(upgradeUrl, postgres.getUsername(), postgres.getPassword())
                .locations("classpath:db/migration").load().migrate();

        try (Connection admin = DriverManager.getConnection(
                upgradeUrl, postgres.getUsername(), postgres.getPassword());
             Statement statement = admin.createStatement()) {
            statement.execute("GRANT SELECT, INSERT, UPDATE, DELETE ON scratchpad_containers,"
                    + " scratchpad_notebooks TO \"" + appRole + "\"");
        }
    }

    @Test
    void oldSingleDocumentBecomesTheDefaultNotebookWithItsBodyAndRevision() throws SQLException {
        try (Connection c = DriverManager.getConnection(
                upgradeUrl, postgres.getUsername(), postgres.getPassword())) {
            assertEquals(2, scalarInt(c, "SELECT count(*) FROM scratchpad_containers"));
            assertEquals(2, scalarInt(c, "SELECT count(*) FROM scratchpad_notebooks"));
            assertEquals(HUMAN_BODY, scalarString(c,
                    "SELECT body_markdown FROM scratchpad_notebooks WHERE id = '" + HUMAN_NOTEBOOK + "'"));
            assertEquals("Default notebook", scalarString(c,
                    "SELECT title FROM scratchpad_notebooks WHERE id = '" + HUMAN_NOTEBOOK + "'"));
            assertEquals(4, scalarInt(c,
                    "SELECT revision FROM scratchpad_notebooks WHERE id = '" + HUMAN_NOTEBOOK + "'"));
            assertEquals(HUMAN_NOTEBOOK, scalarUuid(c,
                    "SELECT container_id FROM scratchpad_notebooks WHERE id = '" + HUMAN_NOTEBOOK + "'"));
            assertNotNull(scalarString(c,
                    "SELECT archived_at::text FROM scratchpad_notebooks WHERE id = '"
                            + OTHER_NOTEBOOK + "'"));
            assertEquals(OTHER_BODY, scalarString(c,
                    "SELECT body_markdown FROM scratchpad_notebooks WHERE id = '"
                            + OTHER_NOTEBOOK + "'"));
            assertEquals(0, scalarInt(c, """
                    SELECT count(*) FROM information_schema.columns
                    WHERE table_schema = 'public' AND table_name = 'scratchpad_containers'
                      AND column_name IN ('body_markdown', 'revision', 'expires_at', 'deleted_at')
                    """));
            assertTrue(scalarInt(c, """
                    SELECT count(*) FROM information_schema.columns
                    WHERE table_schema = 'public' AND table_name = 'scratchpad_notebooks'
                      AND column_name IN ('container_id', 'archived_at', 'revision')
                    """) >= 3);
        }
    }

    @Test
    void rowLevelSecurityKeepsTheContainerPrivateAndAllowsTheAdminBypass() throws SQLException {
        try (Connection c = DriverManager.getConnection(upgradeUrl, appRole, appPassword)) {
            bindOwner(c, HUMAN);
            assertEquals(1, scalarInt(c,
                    "SELECT count(*) FROM scratchpad_notebooks WHERE id = '" + HUMAN_NOTEBOOK + "'"));
            assertEquals(0, scalarInt(c,
                    "SELECT count(*) FROM scratchpad_notebooks WHERE id = '" + OTHER_NOTEBOOK + "'"));
            bindAdmin(c, HUMAN);
            assertEquals(2, scalarInt(c, "SELECT count(*) FROM scratchpad_notebooks"));
        }
    }

    private static void insertUser(Connection c, UUID id, String email) throws SQLException {
        execute(c, "INSERT INTO users (id, email, password_hash, username, status, deleted_at)"
                + " VALUES ('" + id + "', '" + email + "', 'x', '" + id.toString().substring(0, 8)
                + "', 'ACTIVE', NULL)");
    }

    private static void insertOldNotebook(
            Connection c, UUID id, String body, int revision, String expires, String deleted)
            throws SQLException {
        insertOldNotebook(c, id, body, revision, expires, deleted, HUMAN);
    }

    private static void insertOldNotebook(
            Connection c, UUID id, String body, int revision, String expires, String deleted,
            UUID owner) throws SQLException {
        execute(c, "INSERT INTO scratchpad_notebooks (id, owner_principal_type,"
                + " owner_principal_id, home_scope, body_markdown, revision, ttl_days,"
                + " expires_at, deleted_at) VALUES ('" + id + "', 'user', '" + owner
                + "', 'instance', '" + body + "', " + revision + ", 7, now() + interval '"
                + expires + "', " + deleted + ")");
    }

    private static void bindOwner(Connection c, UUID owner) throws SQLException {
        try (PreparedStatement statement = c.prepareStatement(
                "SELECT set_config('app.principal_type', 'user', false),"
                        + " set_config('app.principal_id', ?, false)")) {
            statement.setString(1, owner.toString());
            statement.execute();
        }
    }

    private static void bindAdmin(Connection c, UUID actor) throws SQLException {
        try (PreparedStatement statement = c.prepareStatement(
                "SELECT set_config('app.principal_type', 'user', false),"
                        + " set_config('app.principal_id', ?, false),"
                        + " set_config('app.scratchpad_admin_read', 'on', false)")) {
            statement.setString(1, actor.toString());
            statement.execute();
        }
    }

    private static void execute(Connection c, String sql) throws SQLException {
        try (Statement statement = c.createStatement()) {
            statement.execute(sql);
        }
    }

    private static int scalarInt(Connection c, String sql) throws SQLException {
        try (Statement statement = c.createStatement();
             ResultSet result = statement.executeQuery(sql)) {
            assertTrue(result.next());
            return result.getInt(1);
        }
    }

    private static String scalarString(Connection c, String sql) throws SQLException {
        try (Statement statement = c.createStatement();
             ResultSet result = statement.executeQuery(sql)) {
            assertTrue(result.next());
            return result.getString(1);
        }
    }

    private static UUID scalarUuid(Connection c, String sql) throws SQLException {
        try (Statement statement = c.createStatement();
             ResultSet result = statement.executeQuery(sql)) {
            assertTrue(result.next());
            return result.getObject(1, UUID.class);
        }
    }
}
