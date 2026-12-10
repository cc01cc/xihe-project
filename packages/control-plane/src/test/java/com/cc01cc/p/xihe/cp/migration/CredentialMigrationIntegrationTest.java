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
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * PLAN-0495 T1.1（contract: PLAN-0494 design #4/#5/#6/#8 + PLAN-0495 §方案 1/5）：
 * V63 {@code credentials} / {@code credential_events} 在隔离 PG 全量迁移成功；
 * 关键 CHECK 正反例（owner_type / kind / delivery_tier / status / revision /
 * event_type）、三条索引与 events→credentials FK（ON DELETE CASCADE）断言。
 */
class CredentialMigrationIntegrationTest {
    /** PLAN-eff/task-13 M1（A1）/ task-28：库由 JVM 单例容器下发（模板克隆，HEAD schema）；本类 Flyway 到 HEAD 仅兜底。 */
    static TestDatabaseProvider.DatabaseRef postgres = TestDatabaseProvider.migratedDatabase("credential_mig");

    private static Connection connection;

    @BeforeAll
    static void applyMigrationsOnFreshDatabase() throws SQLException {
        Flyway.configure()
                .dataSource(postgres.jdbcUrl(), postgres.username(), postgres.password())
                .locations("classpath:db/migration")
                .load()
                .migrate();
        connection = DriverManager.getConnection(
                postgres.jdbcUrl(), postgres.username(), postgres.password());
    }

    @Test
    void v63_credentials_table_columns_constraints_and_indexes_applied() throws SQLException {
        assertEquals(1, scalarInt(
                "SELECT count(*) FROM flyway_schema_history WHERE version = '1' AND success = true"),
                "V1 baseline must be recorded as applied");
        assertEquals("uuid", scalarString(
                "SELECT data_type FROM information_schema.columns WHERE table_schema = 'public' "
                        + "AND table_name = 'credentials' AND column_name = 'owner_id'"));
        assertEquals("NO", scalarString(
                "SELECT is_nullable FROM information_schema.columns WHERE table_schema = 'public' "
                        + "AND table_name = 'credentials' AND column_name = 'secret_ciphertext'"));
        assertEquals(5, scalarInt(
                "SELECT count(*) FROM pg_constraint WHERE conname IN ('ck_credentials_owner_type', "
                        + "'ck_credentials_kind', 'ck_credentials_delivery_tier', 'ck_credentials_status', "
                        + "'ck_credentials_revision') AND contype = 'c'"),
                "all credentials CHECK constraints must exist (5 names)");
        assertEquals(1, scalarInt(
                "SELECT count(*) FROM pg_indexes WHERE schemaname = 'public' "
                        + "AND indexname = 'idx_credentials_owner_active' "
                        + "AND indexdef LIKE '%deleted_at IS NULL%'"),
                "owner lookup index must be partial on deleted_at IS NULL");
        assertEquals(1, scalarInt(
                "SELECT count(*) FROM pg_indexes WHERE schemaname = 'public' "
                        + "AND indexname = 'idx_credentials_key_version'"),
                "key version index must exist");
    }

    @Test
    void v63_credential_events_table_and_cascade_fk_applied() throws SQLException {
        assertEquals(1, scalarInt(
                "SELECT count(*) FROM pg_constraint WHERE conname = 'ck_credential_events_type' "
                        + "AND contype = 'c'"));
        assertEquals(1, scalarInt(
                "SELECT count(*) FROM pg_constraint conf "
                        + "JOIN pg_attribute src ON src.attrelid = conf.conrelid "
                        + "AND src.attnum = ANY (conf.conkey) "
                        + "WHERE conf.contype = 'f' "
                        + "AND conf.conrelid = 'credential_events'::regclass "
                        + "AND conf.confrelid = 'credentials'::regclass "
                        + "AND src.attname = 'credential_id' "
                        + "AND conf.confdeltype = 'c'"),
                "credential_events.credential_id FK must be ON DELETE CASCADE (confdeltype 'c')");
        assertEquals(1, scalarInt(
                "SELECT count(*) FROM pg_indexes WHERE schemaname = 'public' "
                        + "AND indexname = 'idx_credential_events_credential_created'"));
    }

    @Test
    void v65CredentialBindingFenceSurvivesTheDataCopyUnderTheNewSourceName() throws SQLException {
        // PLAN-0610 V88: the V65 "one row per subject" fence moves to the credential_binding
        // source; the legacy direct/default fences are dropped after their rows are converted.
        assertEquals(1, scalarInt(
                "SELECT count(*) FROM pg_indexes WHERE schemaname = 'public' "
                        + "AND indexname = 'uq_grants_credential_binding_subject' "
                        + "AND indexdef LIKE '%(subject_type, subject_id)%' "
                        + "AND indexdef LIKE '%source%'"),
                "PLAN-0496 V65 semantics preserved under source='credential_binding'");
        assertEquals(0, scalarInt(
                "SELECT count(*) FROM pg_indexes WHERE schemaname = 'public' "
                        + "AND indexname IN ('uq_grants_direct_subject', 'uq_grants_default_subject')"),
                "the legacy source fences are dropped by V88");
    }

    @Test
    void v66CredentialLeasesTableApplied() throws SQLException {
        assertEquals(1, scalarInt(
                "SELECT count(*) FROM flyway_schema_history WHERE version = '1' AND success = true"),
                "V1 baseline must be recorded as applied");
        for (String column : new String[] {"lease_hash", "credential_id", "principal_id",
                "session_id", "run_id", "workspace_id", "expected_revision", "expires_at"}) {
            assertEquals("NO", scalarString(
                    "SELECT is_nullable FROM information_schema.columns WHERE table_schema = 'public' "
                            + "AND table_name = 'credential_leases' AND column_name = '" + column + "'"),
                    "credential_leases." + column + " must be NOT NULL (0497 I1: bindings are mandatory)");
        }
        assertEquals(1, scalarInt(
                "SELECT count(*) FROM pg_indexes WHERE schemaname = 'public' "
                        + "AND indexname = 'uq_credential_leases_hash'"),
                "the lease token exists only as a unique hash (0497 I2)");
        assertEquals(2, scalarInt(
                "SELECT count(*) FROM pg_indexes WHERE schemaname = 'public' "
                        + "AND indexname IN ('idx_credential_leases_expires', 'idx_credential_leases_credential')"),
                "expiry and per-credential lease indexes must exist");
        assertEquals(1, scalarInt(
                "SELECT count(*) FROM pg_constraint WHERE conname = 'ck_credential_leases_revision' "
                        + "AND contype = 'c'"),
                "expected_revision must respect the 0495 monotonic floor");
        assertEquals(1, scalarInt(
                "SELECT count(*) FROM pg_constraint conf "
                        + "JOIN pg_attribute src ON src.attrelid = conf.conrelid "
                        + "AND src.attnum = ANY (conf.conkey) "
                        + "WHERE conf.contype = 'f' AND conf.conrelid = 'credential_leases'::regclass "
                        + "AND conf.confrelid = 'credentials'::regclass "
                        + "AND src.attname = 'credential_id' AND conf.confdeltype = 'c'"),
                "credential leases reference their credential with ON DELETE CASCADE");

        UUID credentialId = UUID.randomUUID();
        execute("INSERT INTO credentials (id, owner_type, owner_id, label, kind, delivery_tier, "
                + "status, secret_ciphertext, fingerprint, key_version) VALUES ('"
                + credentialId + "'::uuid, 'USER', '" + UUID.randomUUID()
                + "'::uuid, 'lease-target', 'token', 'lease', 'active', 'v1:a:b', 'fp', 'v1')");
        assertThrows(SQLException.class, () -> execute(
                "INSERT INTO credential_leases (id, lease_hash, credential_id, principal_id, "
                + "session_id, run_id, workspace_id, expected_revision, expires_at) VALUES ('"
                + UUID.randomUUID() + "'::uuid, 'hash', '" + credentialId + "'::uuid, '"
                + UUID.randomUUID() + "'::uuid, '" + UUID.randomUUID() + "'::uuid, NULL, '"
                + UUID.randomUUID() + "'::uuid, 1, NOW())"),
                "run_id is a mandatory binding (0497 I1)");
        assertThrows(SQLException.class, () -> execute(
                "INSERT INTO credential_leases (id, lease_hash, credential_id, principal_id, "
                + "session_id, run_id, workspace_id, expected_revision, expires_at) VALUES ('"
                + UUID.randomUUID() + "'::uuid, 'hash', '" + credentialId + "'::uuid, '"
                + UUID.randomUUID() + "'::uuid, '" + UUID.randomUUID() + "'::uuid, '"
                + UUID.randomUUID() + "'::uuid, '" + UUID.randomUUID() + "'::uuid, 0, NOW())"),
                "expected_revision keeps the 0495 monotonic floor");
    }

    @Test
    void valid_rows_insert_and_events_cascade_on_credential_delete() throws SQLException {
        UUID credentialId = UUID.randomUUID();
        UUID ownerId = UUID.randomUUID();
        execute("INSERT INTO credentials (id, owner_type, owner_id, label, kind, delivery_tier, "
                + "status, revision, secret_ciphertext, fingerprint, key_version) VALUES ('"
                + credentialId + "'::uuid, 'USER', '" + ownerId + "'::uuid, 'token-a', 'token', "
                + "'lease', 'active', 1, 'v1:aaaa:bbbb', 'fp123', 'v1')");
        assertEquals(1, scalarInt("SELECT count(*) FROM credentials WHERE id = '" + credentialId
                + "'::uuid AND owner_type = 'USER'"));

        UUID eventId = UUID.randomUUID();
        execute("INSERT INTO credential_events (id, credential_id, event_type, actor, owner_type, "
                + "owner_id) VALUES ('" + eventId + "'::uuid, '" + credentialId + "'::uuid, "
                + "'created', '" + ownerId + "', 'USER', '" + ownerId + "'::uuid)");
        execute("DELETE FROM credentials WHERE id = '" + credentialId + "'::uuid");
        assertEquals(0, scalarInt("SELECT count(*) FROM credential_events WHERE id = '" + eventId
                + "'::uuid"), "deleting the credential must cascade to its events");
    }

    @Test
    void broker_tier_value_is_rejected() {
        assertThrows(SQLException.class, () -> insertCredential("broker", "token", "active", 1),
                "ck_credentials_delivery_tier must reject the reserved broker tier (0495 #9)");
    }

    @Test
    void system_owner_type_is_rejected() {
        assertThrows(SQLException.class, () -> execute(
                "INSERT INTO credentials (id, owner_type, owner_id, label, kind, delivery_tier, "
                        + "status, secret_ciphertext, fingerprint, key_version) VALUES ('"
                        + UUID.randomUUID() + "'::uuid, 'SYSTEM', '" + UUID.randomUUID()
                        + "'::uuid, 'bad-owner', 'token', 'lease', 'active', 'v1:a:b', 'fp', 'v1')"),
                "ck_credentials_owner_type must reject SYSTEM (0494 #5 two-level model)");
    }

    @Test
    void unknown_kind_value_is_rejected() {
        assertThrows(SQLException.class, () -> insertCredential("lease", "oauth_bundle", "active", 1),
                "ck_credentials_kind must reject non-v1 forms (0494 #6)");
    }

    @Test
    void unknown_status_value_is_rejected() {
        assertThrows(SQLException.class, () -> insertCredential("lease", "token", "pending", 1),
                "ck_credentials_status must reject unknown status values (0495 #8)");
    }

    @Test
    void non_positive_revision_is_rejected() {
        assertThrows(SQLException.class, () -> insertCredential("lease", "token", "active", 0),
                "ck_credentials_revision must keep the revision monotonic (0495 #7)");
    }

    @Test
    void unknown_event_type_is_rejected() throws SQLException {
        UUID credentialId = UUID.randomUUID();
        UUID ownerId = UUID.randomUUID();
        execute("INSERT INTO credentials (id, owner_type, owner_id, label, kind, delivery_tier, "
                + "status, secret_ciphertext, fingerprint, key_version) VALUES ('" + credentialId
                + "'::uuid, 'USER', '" + ownerId + "'::uuid, 'event-owner', 'token', 'lease', "
                + "'active', 'v1:a:b', 'fp', 'v1')");
        assertThrows(SQLException.class, () -> execute(
                "INSERT INTO credential_events (id, credential_id, event_type, actor, owner_type, "
                        + "owner_id) VALUES ('" + UUID.randomUUID() + "'::uuid, '" + credentialId
                        + "'::uuid, 'teleported', 'system', 'USER', '" + ownerId + "'::uuid)"),
                "ck_credential_events_type must reject unknown event types");
    }

    @Test
    void aad_v2_and_fingerprint_versions_have_expected_defaults() throws SQLException {
        assertEquals(1, scalarInt(
                "SELECT count(*) FROM flyway_schema_history WHERE version = '1' AND success = true"),
                "V1 baseline must be recorded as applied");
        assertEquals("smallint", scalarString(
                "SELECT data_type FROM information_schema.columns WHERE table_schema = 'public' "
                        + "AND table_name = 'credentials' AND column_name = 'aad_version'"));
        assertEquals("NO", scalarString(
                "SELECT is_nullable FROM information_schema.columns WHERE table_schema = 'public' "
                        + "AND table_name = 'credentials' AND column_name = 'aad_version'"));
        assertEquals("2", scalarString(
                "SELECT column_default FROM information_schema.columns WHERE table_schema = 'public' "
                        + "AND table_name = 'credentials' AND column_name = 'aad_version'"));
        assertEquals("character varying", scalarString(
                "SELECT data_type FROM information_schema.columns WHERE table_schema = 'public' "
                        + "AND table_name = 'credentials' AND column_name = 'fingerprint_version'"));
        assertEquals("'sha256'::character varying", scalarString(
                "SELECT column_default FROM information_schema.columns WHERE table_schema = 'public' "
                        + "AND table_name = 'credentials' AND column_name = 'fingerprint_version'"));

        UUID credentialId = UUID.randomUUID();
        execute("INSERT INTO credentials (id, owner_type, owner_id, label, kind, delivery_tier, "
                + "status, secret_ciphertext, fingerprint, key_version) VALUES ('"
                + credentialId + "'::uuid, 'USER', '" + UUID.randomUUID()
                + "'::uuid, 'legacy-default', 'token', 'lease', 'active', 'v1:a:b', 'fp', 'v1')");
        assertEquals(2, scalarInt("SELECT aad_version FROM credentials WHERE id = '"
                + credentialId + "'::uuid"), "rows default to AAD v2");
        assertEquals("sha256", scalarString("SELECT fingerprint_version FROM credentials WHERE id = '"
                + credentialId + "'::uuid"), "legacy rows default to the bare SHA-256 fingerprint");

        assertThrows(SQLException.class, () -> execute(
                "UPDATE credentials SET aad_version = 3 WHERE id = '" + credentialId + "'::uuid"),
                "ck_credentials_aad_version must reject unknown AAD versions");
        assertThrows(SQLException.class, () -> execute(
                "UPDATE credentials SET aad_version = 1 WHERE id = '" + credentialId + "'::uuid"),
                "ck_credentials_aad_version must reject AAD v1");
        assertThrows(SQLException.class, () -> execute(
                "UPDATE credentials SET fingerprint_version = 'md5' WHERE id = '" + credentialId + "'::uuid"),
                "ck_credentials_fingerprint_version must reject unknown fingerprint versions");
        execute("UPDATE credentials SET aad_version = 2, fingerprint_version = 'hmac-sha256-v1' "
                + "WHERE id = '" + credentialId + "'::uuid");
    }

    private static void insertCredential(String tier, String kind, String status, int revision)
            throws SQLException {
        execute("INSERT INTO credentials (id, owner_type, owner_id, label, kind, delivery_tier, "
                + "status, revision, secret_ciphertext, fingerprint, key_version) VALUES ('"
                + UUID.randomUUID() + "'::uuid, 'USER', '" + UUID.randomUUID() + "'::uuid, 'label', '"
                + kind + "', '" + tier + "', '" + status + "', " + revision
                + ", 'v1:a:b', 'fp', 'v1')");
    }

    private static void execute(String sql) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.executeUpdate(sql);
        }
    }

    private static int scalarInt(String sql) throws SQLException {
        try (Statement statement = connection.createStatement();
             ResultSet rs = statement.executeQuery(sql)) {
            assertTrue(rs.next());
            return rs.getInt(1);
        }
    }

    private static String scalarString(String sql) throws SQLException {
        try (Statement statement = connection.createStatement();
             ResultSet rs = statement.executeQuery(sql)) {
            assertTrue(rs.next());
            return rs.getString(1);
        }
    }
}
