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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * D-2006/task-2010 (V268): the multi-note scratchpad is retired in one migration.
 *
 * <p>The interesting half is the upgrade path, not the fresh DDL: a database stopped at V267
 * carries unexpired, expired and Agent-owned notes. V268 must collapse only the unexpired rows
 * into one notebook per owner, keep the expired bodies out (importing them would revive content
 * whose TTL already closed reads), drop the retired table, and switch the consent / notice
 * resource types without leaving a {@code scratchpad_note} alias behind.</p>
 */
@Testcontainers
class ScratchpadMigrationPostgresTest {

    @Container
    static PostgreSQLContainer postgres = new PostgreSQLContainer("pgvector/pgvector:pg17")
            .withDatabaseName("xihe_cp_v268")
            .withUsername("test")
            .withPassword("test")
            .withLabels(TestContainerLabels.runId());

    private static final UUID HUMAN = UUID.randomUUID();
    private static final UUID AGENT_OWNER = UUID.randomUUID();
    private static final UUID AGENT = UUID.randomUUID();
    private static final String HUMAN_TITLE = "human-title-v268";
    private static final String HUMAN_BODY = "human-body-v268";
    private static final String EXPIRED_BODY = "expired-body-must-not-import";
    private static final String AGENT_BODY = "agent-body-v268";

    private static String upgradeUrl;
    private static String appRole;
    private static String appPassword;

    @BeforeAll
    static void migrateToV267AndSeedLegacyNotes() throws SQLException {
        String adminUrl = postgres.getJdbcUrl();
        String upgradeDb = "xihe_cp_v268_upgrade";
        try (Connection admin = DriverManager.getConnection(
                adminUrl, postgres.getUsername(), postgres.getPassword());
             Statement statement = admin.createStatement()) {
            statement.executeUpdate("DROP DATABASE IF EXISTS " + upgradeDb);
            statement.executeUpdate("CREATE DATABASE " + upgradeDb);
        }
        upgradeUrl = adminUrl.replace("/" + postgres.getDatabaseName(), "/" + upgradeDb);
        Flyway.configure().dataSource(upgradeUrl, postgres.getUsername(), postgres.getPassword())
                .locations("classpath:db/migration")
                .target(MigrationVersion.fromVersion("267"))
                .load().migrate();

        try (Connection c = DriverManager.getConnection(
                upgradeUrl, postgres.getUsername(), postgres.getPassword())) {
            execute(c, "INSERT INTO users (id, email, password_hash, username, status, deleted_at)"
                    + " VALUES ('" + HUMAN + "', 'v268-human@test.local', 'x', 'v268human',"
                    + " 'ACTIVE', NULL)");
            execute(c, "INSERT INTO users (id, email, password_hash, username, status, deleted_at)"
                    + " VALUES ('" + AGENT_OWNER + "', 'v268-owner@test.local', 'x',"
                    + " 'v268owner', 'ACTIVE', NULL)");
            execute(c, "INSERT INTO agent_principals (id, name, created_by_user_id,"
                    + " agent_owner_user_id) VALUES ('" + AGENT + "', 'v268 agent', '"
                    + AGENT_OWNER + "', '" + AGENT_OWNER + "')");
            insertNote(c, HUMAN, "user", HUMAN_TITLE, HUMAN_BODY, "14 days");
            insertNote(c, HUMAN, "user", "expired-title", EXPIRED_BODY, "-1 day");
            insertNote(c, AGENT, "agent_principal", "agent-title", AGENT_BODY, "7 days");
        }

        appRole = "scratchpad_app_" + UUID.randomUUID().toString().replace("-", "").substring(0, 10);
        appPassword = "scratchpad_test_" + UUID.randomUUID().toString().replace("-", "");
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
            statement.execute("GRANT SELECT, INSERT, UPDATE, DELETE ON scratchpad_notebooks TO \""
                    + appRole + "\"");
        }
    }

    @Test
    void unexpiredNotesCollapseIntoOneNotebookPerOwnerAndExpiredBodiesStayOut()
            throws SQLException {
        try (Connection c = DriverManager.getConnection(
                upgradeUrl, postgres.getUsername(), postgres.getPassword())) {
            assertEquals(1, scalarInt(c, "SELECT count(*) FROM scratchpad_notebooks"
                    + " WHERE owner_principal_type = 'user' AND owner_principal_id = '" + HUMAN + "'"));
            assertEquals(1, scalarInt(c, "SELECT count(*) FROM scratchpad_notebooks"
                    + " WHERE owner_principal_type = 'agent_principal'"
                    + " AND owner_principal_id = '" + AGENT + "'"));
            assertEquals(0, scalarInt(c, "SELECT count(*) FROM scratchpad_notebooks"
                    + " WHERE body_markdown LIKE '%" + EXPIRED_BODY + "%'"),
                    "an expired note must not be revived by being imported");
            assertEquals(1, scalarInt(c, "SELECT count(*) FROM scratchpad_notebooks"
                    + " WHERE body_markdown LIKE '%" + HUMAN_BODY + "%'"));
            assertEquals(1, scalarInt(c, "SELECT count(*) FROM scratchpad_notebooks"
                    + " WHERE body_markdown LIKE '%" + AGENT_BODY + "%'"));
            assertEquals(0, scalarInt(c, "SELECT count(*) FROM information_schema.tables"
                    + " WHERE table_schema = 'public' AND table_name = 'scratchpad_notes'"),
                    "the retired multi-note table must be gone, not just unused");
        }
    }

    @Test
    void theConsentAndNoticeEnumsSwitchToTheNotebookNameWithoutAnAlias() throws SQLException {
        try (Connection c = DriverManager.getConnection(
                upgradeUrl, postgres.getUsername(), postgres.getPassword());
             Statement statement = c.createStatement()) {
            try (ResultSet constraint = statement.executeQuery(
                    "SELECT pg_get_constraintdef(oid) FROM pg_constraint"
                            + " WHERE conname = 'ck_agent_user_data_consents_resource_type'")) {
                assertTrue(constraint.next());
                assertTrue(constraint.getString(1).contains("scratchpad_notebook"));
                assertFalse(constraint.getString(1).contains("scratchpad_note'"));
            }
            try (ResultSet constraint = statement.executeQuery(
                    "SELECT pg_get_constraintdef(oid) FROM pg_constraint"
                            + " WHERE conname = 'ck_human_notifications_security_shape'")) {
                assertTrue(constraint.next());
                assertTrue(constraint.getString(1).contains("scratchpad_notebook"));
                assertFalse(constraint.getString(1).contains("scratchpad_note'"));
            }
        }
    }

    @Test
    void theOwnerPrincipalRemainsTheRowLevelBoundaryAndBreaksGlassOnDemand() throws SQLException {
        UUID otherHuman = UUID.randomUUID();
        UUID notebookId = UUID.randomUUID();
        try (Connection admin = DriverManager.getConnection(
                upgradeUrl, postgres.getUsername(), postgres.getPassword());
             PreparedStatement user = admin.prepareStatement(
                     "INSERT INTO users (id, email, password_hash, username, status, deleted_at)"
                             + " VALUES (?, ?, 'x', ?, 'ACTIVE', NULL)")) {
            user.setObject(1, otherHuman);
            user.setString(2, "v268-other-" + otherHuman + "@test.local");
            user.setString(3, "v268other" + otherHuman.toString().substring(0, 8));
            user.executeUpdate();
        }
        try (Connection admin = DriverManager.getConnection(
                upgradeUrl, postgres.getUsername(), postgres.getPassword());
             PreparedStatement insert = admin.prepareStatement(
                     "INSERT INTO scratchpad_notebooks (id, owner_principal_type,"
                             + " owner_principal_id, home_scope, body_markdown, revision,"
                             + " ttl_days, expires_at) VALUES (?, 'user', ?, 'instance', '', 0,"
                             + " 7, now() + interval '7 days')")) {
            insert.setObject(1, notebookId);
            insert.setObject(2, otherHuman);
            insert.executeUpdate();
        }

        try (Connection connection = DriverManager.getConnection(
                upgradeUrl, appRole, appPassword)) {
            connection.setAutoCommit(false);
            assertThrows(SQLException.class, () -> insertAsPrincipal(
                    connection, UUID.randomUUID(), AGENT_OWNER));
            connection.rollback();

            setPrincipal(connection, otherHuman, false);
            assertEquals(1, countVisible(connection, notebookId));

            setPrincipal(connection, AGENT_OWNER, false);
            assertEquals(0, countVisible(connection, notebookId));

            setPrincipal(connection, AGENT_OWNER, true);
            assertEquals(1, countVisible(connection, notebookId));
            connection.rollback();
        }

        try (Connection connection = DriverManager.getConnection(
                upgradeUrl, appRole, appPassword);
             Statement metadata = connection.createStatement()) {
            try (ResultSet row = metadata.executeQuery(
                    "SELECT relrowsecurity, relforcerowsecurity FROM pg_class"
                            + " WHERE oid = 'public.scratchpad_notebooks'::regclass")) {
                assertTrue(row.next());
                assertTrue(row.getBoolean(1));
                assertTrue(row.getBoolean(2));
            }
            try (ResultSet columns = metadata.executeQuery(
                    "SELECT column_name, is_nullable FROM information_schema.columns"
                            + " WHERE table_schema = 'public'"
                            + " AND table_name = 'scratchpad_notebooks'"
                            + " AND column_name = 'home_scope'")) {
                assertTrue(columns.next());
                assertEquals("home_scope", columns.getString(1));
                assertEquals("NO", columns.getString(2));
            }
        }
    }

    @Test
    void theOwnerPairIsUniqueAndCapacityIsExplicit() throws SQLException {
        try (Connection c = DriverManager.getConnection(
                upgradeUrl, postgres.getUsername(), postgres.getPassword());
             PreparedStatement user = c.prepareStatement(
                     "INSERT INTO users (id, email, password_hash, username, status, deleted_at)"
                             + " VALUES (?, ?, 'x', ?, 'ACTIVE', NULL)")) {
            UUID unique = UUID.randomUUID();
            user.setObject(1, unique);
            user.setString(2, "v268-unique-" + unique + "@test.local");
            user.setString(3, "v268unique" + unique.toString().substring(0, 8));
            user.executeUpdate();
        }
        try (Connection c = DriverManager.getConnection(
                upgradeUrl, postgres.getUsername(), postgres.getPassword());
             Statement statement = c.createStatement()) {
            try (ResultSet constraint = statement.executeQuery(
                    "SELECT pg_get_constraintdef(oid) FROM pg_constraint"
                            + " WHERE conname = 'uq_scratchpad_notebook_owner'")) {
                assertTrue(constraint.next());
                assertTrue(constraint.getString(1).contains("owner_principal_type"));
            }
            try (ResultSet constraint = statement.executeQuery(
                    "SELECT pg_get_constraintdef(oid) FROM pg_constraint"
                            + " WHERE conname = 'ck_scratchpad_notebook_capacity'")) {
                assertTrue(constraint.next());
                assertTrue(constraint.getString(1).contains("1048576"));
            }
        }
    }

    private static void insertNote(Connection connection, UUID owner, String ownerType,
                                   String title, String body, String expiry) throws SQLException {
        try (PreparedStatement insert = connection.prepareStatement(
                "INSERT INTO scratchpad_notes (id, owner_principal_type, owner_principal_id,"
                        + " home_scope, context_workspace_id, title, body, expires_at)"
                        + " VALUES (?, ?, ?, 'instance', NULL, ?, ?, now() + interval '" + expiry
                        + "')")) {
            insert.setObject(1, UUID.randomUUID());
            insert.setString(2, ownerType);
            insert.setObject(3, owner);
            insert.setString(4, title);
            insert.setString(5, body);
            insert.executeUpdate();
        }
    }

    private static void insertAsPrincipal(Connection connection, UUID notebookId, UUID owner)
            throws SQLException {
        try (PreparedStatement insert = connection.prepareStatement(
                "INSERT INTO scratchpad_notebooks (id, owner_principal_type,"
                        + " owner_principal_id, home_scope, body_markdown, revision, ttl_days,"
                        + " expires_at) VALUES (?, 'user', ?, 'instance', '', 0, 7,"
                        + " now() + interval '7 days')")) {
            insert.setObject(1, notebookId);
            insert.setObject(2, owner);
            insert.executeUpdate();
        }
    }

    private static void setPrincipal(Connection connection, UUID principalId, boolean adminRead)
            throws SQLException {
        try (PreparedStatement configure = connection.prepareStatement(
                "SELECT set_config('app.principal_type', 'user', true),"
                        + " set_config('app.principal_id', ?, true),"
                        + " set_config('app.scratchpad_admin_read', ?, true)")) {
            configure.setString(1, principalId.toString());
            configure.setString(2, adminRead ? "on" : "off");
            configure.execute();
        }
    }

    private static int countVisible(Connection connection, UUID notebookId) throws SQLException {
        try (PreparedStatement count = connection.prepareStatement(
                "SELECT COUNT(*) FROM scratchpad_notebooks WHERE id = ?")) {
            count.setObject(1, notebookId);
            try (ResultSet row = count.executeQuery()) {
                row.next();
                return row.getInt(1);
            }
        }
    }

    private static int scalarInt(Connection connection, String sql) throws SQLException {
        try (Statement statement = connection.createStatement();
             ResultSet row = statement.executeQuery(sql)) {
            row.next();
            return row.getInt(1);
        }
    }

    private static void execute(Connection connection, String sql) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }
}
