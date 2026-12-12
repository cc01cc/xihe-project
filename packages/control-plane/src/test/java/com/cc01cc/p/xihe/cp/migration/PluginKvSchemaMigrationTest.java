package com.cc01cc.p.xihe.cp.migration;

import com.cc01cc.p.xihe.cp.integration.TestDatabaseProvider;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PluginKvSchemaMigrationTest {
    static TestDatabaseProvider.DatabaseRef postgres =
            TestDatabaseProvider.migratedDatabase("plugin_kv_schema");
    private static final String KV = "plugin_kv";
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
    @Test
    void v141AppliedOnTopOfThePluginChain() throws SQLException {
        assertEquals(1, scalarInt(
                "SELECT count(*) FROM flyway_schema_history WHERE version = '1' AND success"));
        assertTrue(scalarString(
                "SELECT description FROM flyway_schema_history WHERE version = '1'")
                .toLowerCase().contains("baseline"),
                "V1 must be the baseline schema migration");
    }
    @Test
    void kvCarriesExactlyTheFrozenColumns() throws SQLException {
        List<String> names = new ArrayList<>();
        List<String> types = new ArrayList<>();
        List<String> nullables = new ArrayList<>();
        List<Integer> lengths = new ArrayList<>();
        List<String> defaults = new ArrayList<>();
        readColumns(names, types, nullables, lengths, defaults);
        assertEquals(List.of("binding_id", "namespace", "key", "value", "version", "expires_at",
                "orphaned_at", "updated_at"), names);
        assertEquals(List.of("uuid", "character varying", "character varying", "jsonb", "bigint",
                "timestamp with time zone", "timestamp with time zone", "timestamp with time zone"),
                types);
        assertEquals(List.of("NO", "NO", "NO", "NO", "NO", "YES", "YES", "NO"), nullables);
        assertEquals(List.of(0, 64, 256, 0, 0, 0, 0, 0), lengths);
        assertTrue(defaults.get(4).startsWith("1"), "version defaults to 1, got " + defaults.get(4));
        assertTrue(defaults.get(7).toLowerCase().contains("now()"),
                "updated_at defaults to now(), got " + defaults.get(7));
    }
    @Test
    void primaryKeyIsTheFullPointLookupTuple() throws SQLException {
        assertEquals(List.of("binding_id", "namespace", "key"), strings(
                "SELECT a.attname FROM pg_index i"
                        + " JOIN pg_attribute a ON a.attrelid = i.indrelid AND a.attnum = ANY(i.indkey)"
                        + " WHERE i.indrelid = 'plugin_kv'::regclass AND i.indisprimary"
                        + " ORDER BY array_position(i.indkey, a.attnum)"));
    }
    @Test
    void indexesServeTheThreeAccessPathsTheSpecNames() throws SQLException {
        String prefix = indexDefinition("idx_plugin_kv_prefix");
        assertNotNull(prefix, "idx_plugin_kv_prefix is missing");
        assertTrue(prefix.contains("(binding_id, namespace, key"),
                "prefix index must lead with binding_id + namespace: " + prefix);
        assertTrue(prefix.contains("text_pattern_ops"), "prefix index needs text_pattern_ops: " + prefix);
        String expires = indexDefinition("idx_plugin_kv_expires_at");
        assertNotNull(expires, "idx_plugin_kv_expires_at is missing");
        assertTrue(expires.contains("(expires_at)"), expires);
        assertTrue(expires.contains("WHERE (expires_at IS NOT NULL)"),
                "expiry sweep index must be partial: " + expires);
        String orphaned = indexDefinition("idx_plugin_kv_orphaned_at");
        assertNotNull(orphaned, "idx_plugin_kv_orphaned_at is missing");
        assertTrue(orphaned.contains("(orphaned_at)"), orphaned);
        assertTrue(orphaned.contains("WHERE (orphaned_at IS NOT NULL)"),
                "purge scan entry must be partial: " + orphaned);
    }
    @Test
    void kvHasNoForeignKeyAtAll() throws SQLException {
        assertEquals(List.of(), strings(
                "SELECT conname FROM pg_constraint"
                        + " WHERE conrelid = 'plugin_kv'::regclass AND contype = 'f'"),
                "plugin_kv must stay FK-free (spec/data-plane.md DP-6a)");
    }
    @Test
    void kvRowMayExistForABindingThatNeverExisted() throws SQLException {
        UUID phantom = UUID.randomUUID();
        insertKvRow(phantom, "default", "orphan-by-construction", "{\"v\":1}", null);
        assertEquals(1, scalarInt("SELECT count(*) FROM plugin_kv WHERE binding_id = '"
                + phantom + "'"));
    }
    @Test
    void uninstallIsNotBlockedAndLeavesAnOrphanRow() throws SQLException {
        UUID workspaceId = seedWorkspace();
        String pluginId = "official.orphan-probe";
        insertPlugin(pluginId, "sha256:orphan-probe");
        UUID bindingId = insertBinding(workspaceId, pluginId, "sha256:orphan-probe", "enabled");
        insertKvRow(bindingId, "default", "counter", "{\"n\":7}", null);
        execute("DELETE FROM plugin_bindings WHERE id = ?", bindingId);
        assertEquals(1, scalarInt("SELECT count(*) FROM plugin_kv WHERE binding_id = '"
                + bindingId + "'"));
        UUID rebound = insertBinding(workspaceId, pluginId, "sha256:orphan-probe", "pending");
        assertEquals(1, scalarInt("SELECT count(*) FROM plugin_bindings WHERE workspace_id = '"
                + workspaceId + "' AND plugin_id = '" + pluginId + "'"),
                "the reinstall must not be blocked by the orphan (" + rebound + ")");
        execute("UPDATE plugin_kv SET orphaned_at = now() - interval '604801 seconds'"
                + " WHERE binding_id = ?", bindingId);
        assertEquals(1, scalarInt(
                "SELECT count(*) FROM plugin_kv WHERE coalesce(orphaned_at, updated_at)"
                        + " < now() - interval '604800 seconds'"));
    }
    @Test
    void duplicateTripleIsRejectedByThePrimaryKey() throws SQLException {
        UUID bindingId = UUID.randomUUID();
        insertKvRow(bindingId, "default", "dup", "{\"v\":1}", null);
        assertSqlState("23505", () ->
                insertKvRow(bindingId, "default", "dup", "{\"v\":2}", null));
    }
    @Test
    void versionMustStartAtOne() throws SQLException {
        UUID bindingId = UUID.randomUUID();
        assertSqlState("23514", () -> execute(
                "INSERT INTO plugin_kv (binding_id, namespace, key, value, version)"
                        + " VALUES (?, 'default', 'zero', '{}'::jsonb, 0)", bindingId));
    }
    @Test
    void valueIsMandatory() throws SQLException {
        UUID bindingId = UUID.randomUUID();
        assertSqlState("23502", () -> execute(
                "INSERT INTO plugin_kv (binding_id, namespace, key, value)"
                        + " VALUES (?, 'default', 'null-value', NULL)", bindingId));
    }
    @Test
    void expiresAtAndOrphanedAtAreNullableTimestamps() throws SQLException {
        UUID bindingId = UUID.randomUUID();
        insertKvRow(bindingId, "default", "ttl", "{}", "now() + interval '60 seconds'");
        assertEquals(1, scalarInt("SELECT count(*) FROM plugin_kv WHERE binding_id = '"
                + bindingId + "' AND expires_at IS NOT NULL AND orphaned_at IS NULL"));
    }
    private static void readColumns(List<String> names, List<String> types, List<String> nullables,
            List<Integer> lengths, List<String> defaults) throws SQLException {
        try (Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery(
                     "SELECT column_name, data_type, is_nullable, character_maximum_length,"
                             + " coalesce(column_default, '') FROM information_schema.columns"
                             + " WHERE table_schema = 'public' AND table_name = '" + KV + "'"
                             + " ORDER BY ordinal_position")) {
            while (rows.next()) {
                names.add(rows.getString(1));
                types.add(rows.getString(2));
                nullables.add(rows.getString(3));
                lengths.add(rows.getInt(4));
                defaults.add(rows.getString(5));
            }
        }
    }
    private static String indexDefinition(String indexName) throws SQLException {
        return scalarString(
                "SELECT indexdef FROM pg_indexes WHERE tablename = '" + KV + "'"
                        + " AND indexname = '" + indexName + "'");
    }
    private static UUID seedWorkspace() throws SQLException {
        UUID workspaceId = UUID.randomUUID();
        execute("INSERT INTO workspaces (id, name) VALUES (?, ?)",
                workspaceId, "kv-ws-" + workspaceId);
        return workspaceId;
    }
    private static void insertPlugin(String pluginId, String digest) throws SQLException {
        execute("INSERT INTO plugins (id, digest, version, source, manifest)"
                        + " VALUES (?, ?, '1.0.0', 'builtin', '{\"manifestVersion\":\"1\"}'::jsonb)",
                pluginId, digest);
    }
    private static UUID insertBinding(UUID workspaceId, String pluginId, String digest, String state)
            throws SQLException {
        UUID bindingId = UUID.randomUUID();
        execute("INSERT INTO plugin_bindings (id, plugin_id, digest, version, workspace_id, state)"
                + " VALUES (?, ?, ?, '1.0.0', ?, ?)", bindingId, pluginId, digest, workspaceId, state);
        return bindingId;
    }
    private static void insertKvRow(UUID bindingId, String namespace, String key, String jsonText,
            String expiresAt) throws SQLException {
        String expires = expiresAt == null ? "NULL" : expiresAt;
        execute("INSERT INTO plugin_kv (binding_id, namespace, key, value, expires_at)"
                + " VALUES (?, ?, ?, CAST(? AS jsonb), " + expires + ")",
                bindingId, namespace, key, jsonText);
    }
    private static void assertSqlState(String sqlState, SqlCall call) {
        SQLException failure = assertThrows(SQLException.class, call::run);
        assertEquals(sqlState, failure.getSQLState(), failure.getMessage());
    }
    private interface SqlCall {
        void run() throws SQLException;
    }
    private static void execute(String sql, Object... arguments) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            for (int index = 0; index < arguments.length; index++) {
                statement.setObject(index + 1, arguments[index]);
            }
            statement.execute();
        }
    }
    private static int scalarInt(String sql) throws SQLException {
        try (Statement statement = connection.createStatement();
             ResultSet result = statement.executeQuery(sql)) {
            result.next();
            return result.getInt(1);
        }
    }
    private static String scalarString(String sql) throws SQLException {
        try (Statement statement = connection.createStatement();
             ResultSet result = statement.executeQuery(sql)) {
            result.next();
            return result.getString(1);
        }
    }
    private static List<String> strings(String sql) throws SQLException {
        List<String> values = new ArrayList<>();
        try (Statement statement = connection.createStatement();
             ResultSet result = statement.executeQuery(sql)) {
            while (result.next()) {
                values.add(result.getString(1));
            }
        }
        return values;
    }
}
