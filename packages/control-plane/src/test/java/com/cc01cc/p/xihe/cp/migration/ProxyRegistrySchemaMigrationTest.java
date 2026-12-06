package com.cc01cc.p.xihe.cp.migration;

import com.cc01cc.p.xihe.cp.integration.TestDatabaseProvider;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * task-1989 / D-2004 §2: the real PostgreSQL shape of the proxy registry and its three policy
 * layers.
 *
 * <p>Real PG + Flyway to head, same base as {@link PluginKvSchemaMigrationTest}: H2 builds its
 * schema from JPA entities, so it cannot prove a CHECK constraint, an array dimension or the
 * seeded instance rows. The behaviour assertions below are the acceptance text: socks5h rejected,
 * one row per exit kind, session rows carry no boundary, and a frozen Run row is keyed by
 * (run, exit kind).</p>
 */
class ProxyRegistrySchemaMigrationTest {

    static TestDatabaseProvider.DatabaseRef postgres =
            TestDatabaseProvider.migratedDatabase("proxy_registry_schema");

    private static Connection connection;

    @BeforeAll
    static void migrateToHead() throws SQLException {
        Flyway.configure()
                .dataSource(postgres.jdbcUrl(), postgres.username(), postgres.password())
                .locations("classpath:db/migration")
                .load()
                .migrate();
        connection = DriverManager.getConnection(
                postgres.jdbcUrl(), postgres.username(), postgres.password());
    }

    private static long count(String sql) throws SQLException {
        try (Statement statement = connection.createStatement();
             ResultSet rs = statement.executeQuery(sql)) {
            rs.next();
            return rs.getLong(1);
        }
    }

    private static void execute(String sql) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    @Test
    void allFiveTablesExist() throws SQLException {
        assertEquals(5, count("""
                SELECT count(*) FROM information_schema.tables
                WHERE table_schema = 'public' AND table_name IN (
                    'proxy_registry', 'proxy_instance_policy', 'proxy_workspace_policy',
                    'proxy_session_selection', 'proxy_run_freeze')
                """));
    }

    @Test
    void instanceSeedCoversExactlyTheThreeProductEgresses() throws SQLException {
        assertEquals(3, count("SELECT count(*) FROM proxy_instance_policy"));
        assertEquals(1, count("""
                SELECT count(*) FROM proxy_instance_policy
                WHERE exit_kind = 'provider_connection' AND default_selection = 'direct'
                  AND allow_direct AND approved_proxy_keys = '{}'::text[]
                """));
        assertEquals(1, count("""
                SELECT count(*) FROM proxy_instance_policy
                WHERE exit_kind = 'remote_mcp'
                """));
        assertEquals(1, count("""
                SELECT count(*) FROM proxy_instance_policy
                WHERE exit_kind = 'node_download'
                """));
    }

    @Test
    void registryRejectsSocks5hAtTheDatabaseLevel() throws SQLException {
        SQLException failure = assertThrows(SQLException.class, () -> execute("""
                INSERT INTO proxy_registry
                    (id, proxy_key, label, protocol, host, port, exit_kind)
                VALUES
                    ('00000000-0000-0000-0000-000000000001', 'socksh-test', 'socksh',
                     'socks5h', '127.0.0.1', 1080, 'provider_connection')
                """));

        assertTrue(failure.getMessage().contains("ck_proxy_registry_protocol"));
    }

    @Test
    void registryKeyIsUniqueAndHealthDefaultsToUnknown() throws SQLException {
        execute("""
                INSERT INTO proxy_registry
                    (id, proxy_key, label, protocol, host, port, exit_kind)
                VALUES
                    ('00000000-0000-0000-0000-000000000002', 'corp-https', 'corp',
                     'https', 'proxy.corp.test', 8443, 'provider_connection')
                """);
        assertEquals(1, count("""
                SELECT count(*) FROM proxy_registry
                WHERE proxy_key = 'corp-https' AND health_status = 'unknown' AND enabled
                """));

        SQLException duplicate = assertThrows(SQLException.class, () -> execute("""
                INSERT INTO proxy_registry
                    (id, proxy_key, label, protocol, host, port, exit_kind)
                VALUES
                    ('00000000-0000-0000-0000-000000000003', 'corp-https', 'corp-copy',
                     'https', 'proxy.corp.test', 8443, 'provider_connection')
                """));
        assertTrue(duplicate.getMessage().contains("uq_proxy_registry_key"));
    }

    @Test
    void registryKeyShapeAndPortBoundsAreEnforced() throws SQLException {
        SQLException badKey = assertThrows(SQLException.class, () -> execute("""
                INSERT INTO proxy_registry
                    (id, proxy_key, label, protocol, host, port, exit_kind)
                VALUES
                    ('00000000-0000-0000-0000-000000000004', '-bad-key', 'bad',
                     'http', 'proxy.corp.test', 8080, 'remote_mcp')
                """));
        assertTrue(badKey.getMessage().contains("ck_proxy_registry_key"));

        SQLException badPort = assertThrows(SQLException.class, () -> execute("""
                INSERT INTO proxy_registry
                    (id, proxy_key, label, protocol, host, port, exit_kind)
                VALUES
                    ('00000000-0000-0000-0000-000000000005', 'bad-port', 'bad',
                     'http', 'proxy.corp.test', 0, 'remote_mcp')
                """));
        assertTrue(badPort.getMessage().contains("ck_proxy_registry_port"));

        SQLException trailingPunctuation = assertThrows(SQLException.class, () -> execute("""
                INSERT INTO proxy_registry
                    (id, proxy_key, label, protocol, host, port, exit_kind)
                VALUES
                    ('00000000-0000-0000-0000-000000000006', 'trailing-', 'bad',
                     'http', 'proxy.corp.test', 8080, 'remote_mcp')
                """));
        assertTrue(trailingPunctuation.getMessage().contains("ck_proxy_registry_key"));
    }

    @Test
    void workspaceRowMayInheritButCannotStoreAnEmptySelection() throws SQLException {
        execute("""
                INSERT INTO users (id, email, password_hash, username)
                VALUES ('40000000-0000-0000-0000-000000000001', 'proxy-test@example.test',
                        'x', 'proxy-test')
                """);
        execute("""
                INSERT INTO workspaces (id, name, access)
                VALUES ('10000000-0000-0000-0000-000000000001', 'proxy-ws', 'write')
                """);
        execute("""
                INSERT INTO proxy_workspace_policy (workspace_id, exit_kind, selection)
                VALUES ('10000000-0000-0000-0000-000000000001', 'provider_connection', NULL)
                """);
        assertEquals(1, count("""
                SELECT count(*) FROM proxy_workspace_policy
                WHERE selection IS NULL AND exit_kind = 'provider_connection'
                """));

        SQLException badSelection = assertThrows(SQLException.class, () -> execute("""
                INSERT INTO proxy_workspace_policy (workspace_id, exit_kind, selection)
                VALUES ('10000000-0000-0000-0000-000000000001', 'remote_mcp', 'proxy:')
                """));
        assertTrue(badSelection.getMessage().contains("ck_proxy_workspace_policy_selection"));
    }

    @Test
    void sessionTableHasNoBoundaryColumns() throws SQLException {
        assertEquals(0, count("""
                SELECT count(*) FROM information_schema.columns
                WHERE table_name = 'proxy_session_selection'
                  AND column_name IN ('approved_proxy_keys', 'allow_direct', 'min_value', 'max_value')
                """));
    }

    @Test
    void runFreezeIsKeyedByRunAndExitKindAndCannotBeDuplicated() throws SQLException {
        execute("""
                INSERT INTO sessions
                    (id, user_id, isolation_mode, archived, config_snapshot)
                VALUES ('20000000-0000-0000-0000-000000000001',
                        '40000000-0000-0000-0000-000000000001',
                        'workspace', FALSE, '{}'::jsonb)
                """);
        execute("""
                INSERT INTO session_branches (id, session_id)
                VALUES ('50000000-0000-0000-0000-000000000001',
                        '20000000-0000-0000-0000-000000000001')
                """);
        execute("""
                INSERT INTO chat_runs
                    (id, session_id, user_id, idempotency_key, request_hash, tool_mode,
                     status, origin, branch_id, trigger_source,
                     context_template_snapshot, skills_snapshot, plugin_snapshot,
                     config_snapshot, permission_snapshot)
                VALUES ('30000000-0000-0000-0000-000000000001',
                        '20000000-0000-0000-0000-000000000001',
                        '40000000-0000-0000-0000-000000000001',
                        'proxy-freeze-run', 'x', 'none', 'running', 'user_submission',
                        '50000000-0000-0000-0000-000000000001', 'user',
                        '{}'::jsonb, '{}'::jsonb, '{}'::jsonb, '{}'::jsonb, '{}'::jsonb)
                """);
        execute("""
                INSERT INTO proxy_run_freeze
                    (run_id, exit_kind, selection, registry_revision)
                VALUES ('30000000-0000-0000-0000-000000000001', 'provider_connection',
                        'direct', 3)
                """);
        assertEquals(1, count("""
                SELECT count(*) FROM proxy_run_freeze
                WHERE run_id = '30000000-0000-0000-0000-000000000001'
                  AND exit_kind = 'provider_connection' AND selection = 'direct'
                """));

        SQLException duplicate = assertThrows(SQLException.class, () -> execute("""
                INSERT INTO proxy_run_freeze
                    (run_id, exit_kind, selection, registry_revision)
                VALUES ('30000000-0000-0000-0000-000000000001', 'provider_connection',
                        'proxy:corp-https', 3)
                """));
        assertTrue(duplicate.getMessage().contains("proxy_run_freeze_pkey"));
    }
}
