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
 * PLAN-0489 T1.1（contract: PLAN-0486 spec v3.4 §1）：V58 {@code scheduled_tasks}
 * 在隔离 PG 全量迁移成功；关键 CHECK 正反例（expires_at / session_target /
 * prompt / status）与两条（+quota 共三条）索引断言；V60 创建者归属列
 * {@code agent_principal_id}（FK SET NULL + 部分索引 + 删除降级）同批断言。
 */
class ScheduledTaskMigrationIntegrationTest {
    /** PLAN-eff/task-13 M1（A1）/ task-18：库由 JVM 单例容器下发（模板克隆，HEAD schema）；本类 Flyway 到 HEAD 仅兜底。 */
    static TestDatabaseProvider.DatabaseRef postgres = TestDatabaseProvider.migratedDatabase("scheduled_task");

    private static Connection connection;
    private static UUID userId;
    private static UUID workspaceId;
    private static UUID sessionId;

    @BeforeAll
    static void applyMigrationsOnFreshDatabase() throws SQLException {
        Flyway.configure()
                .dataSource(postgres.jdbcUrl(), postgres.username(), postgres.password())
                .locations("classpath:db/migration")
                .load()
                .migrate();
        connection = DriverManager.getConnection(
                postgres.jdbcUrl(), postgres.username(), postgres.password());
        userId = UUID.randomUUID();
        workspaceId = UUID.randomUUID();
        sessionId = UUID.randomUUID();
        execute("INSERT INTO users (id, email, password_hash, username) VALUES ('" + userId
                + "'::uuid, 'sched-" + userId + "@test.local', 'hash', 'x' || left(md5(random()::text), 31))");
        // V89 dropped workspaces.owner_id: ownership is the WS_OWNER workspace-scope binding.
        execute("INSERT INTO workspaces (id, name) VALUES ('" + workspaceId
                + "'::uuid, 'sched-workspace')");
        execute("INSERT INTO grant_preset_bindings (id, role_id, subject_type, subject_id, scope_type, scope_id)"
                + " SELECT gen_random_uuid(), r.id, 'user', '" + userId
                + "'::uuid, 'workspace', '" + workspaceId
                + "'::uuid FROM grant_presets r WHERE r.name = 'WS_OWNER'");
        execute("INSERT INTO sessions (id, workspace_id, user_id, title, config_snapshot)"
                + " VALUES ('" + sessionId + "'::uuid, '" + workspaceId + "'::uuid, '" + userId
                + "'::uuid, 'sched-session', '{}'::jsonb)");
    }

    @Test
    void v58_scheduled_tasks_table_constraints_and_indexes_applied() throws SQLException {
        assertEquals(1, scalarInt(
                "SELECT count(*) FROM flyway_schema_history WHERE version = '1' AND success = true"),
                "V1 baseline must be recorded as applied");
        assertEquals("jsonb", scalarString(
                "SELECT data_type FROM information_schema.columns WHERE table_schema = 'public' "
                        + "AND table_name = 'scheduled_tasks' AND column_name = 'payload'"));
        // V58 originally created this NOT NULL; V171 (D-1706 ③) relaxed it to allow event-triggered
        // rows with no scheduled instant. Asserted here at HEAD (this class migrates to HEAD), with
        // the V171 test below pinning which migration is responsible.
        assertEquals("YES", scalarString(
                "SELECT is_nullable FROM information_schema.columns WHERE table_schema = 'public' "
                        + "AND table_name = 'scheduled_tasks' AND column_name = 'next_fire_at'"),
                "next_fire_at is nullable at HEAD (V171 relaxed V58's NOT NULL)");
        assertEquals(7, scalarInt(
                "SELECT count(*) FROM pg_constraint WHERE conname IN ('ck_scheduled_tasks_trigger_kind', "
                        + "'ck_scheduled_tasks_target_kind', 'ck_scheduled_tasks_status', "
                        + "'ck_scheduled_tasks_cron_expr', 'ck_scheduled_tasks_expires_at', "
                        + "'ck_scheduled_tasks_session_target', 'ck_scheduled_tasks_prompt') "
                        + "AND contype = 'c'"),
                "all scheduled_tasks CHECK constraints must exist (7 names)");
        assertEquals(1, scalarInt(
                "SELECT count(*) FROM pg_indexes WHERE schemaname = 'public' "
                        + "AND indexname = 'idx_scheduled_tasks_due' AND indexdef LIKE '%status%scheduled%'"),
                "due scan index must be partial on status='scheduled'");
        assertEquals(1, scalarInt(
                "SELECT count(*) FROM pg_indexes WHERE schemaname = 'public' "
                        + "AND indexname = 'idx_scheduled_tasks_workspace_created_at'"),
                "workspace listing index must exist");
        assertEquals(1, scalarInt(
                "SELECT count(*) FROM pg_indexes WHERE schemaname = 'public' "
                        + "AND indexname = 'idx_scheduled_tasks_user_status'"),
                "principal quota index must exist");
    }

    @Test
    void valid_delay_once_and_cron_rows_insert() throws SQLException {
        UUID delayId = UUID.randomUUID();
        execute("INSERT INTO scheduled_tasks (id, workspace_id, user_id, trigger_kind, timezone, "
                + "target_kind, payload, status, next_fire_at, expires_at) VALUES ('" + delayId
                + "'::uuid, '" + workspaceId + "'::uuid, '" + userId + "'::uuid, 'delay_once', 'UTC', "
                + "'job_dispatch', '{\"command\":\"echo\",\"args\":[\"hi\"]}'::jsonb, 'scheduled', "
                + "NOW() + interval '1 minute', NOW() + interval '7 days')");
        assertEquals(1, scalarInt("SELECT count(*) FROM scheduled_tasks WHERE id = '" + delayId
                + "'::uuid AND trigger_kind = 'delay_once' AND status = 'scheduled'"));

        UUID cronId = UUID.randomUUID();
        execute("INSERT INTO scheduled_tasks (id, workspace_id, user_id, trigger_kind, cron_expr, "
                + "timezone, target_kind, target_session_id, prompt, status, next_fire_at) VALUES ('"
                + cronId + "'::uuid, '" + workspaceId + "'::uuid, '" + userId + "'::uuid, 'cron', "
                + "'*/5 * * * *', 'UTC', 'session_wakeup', '" + sessionId + "'::uuid, 'daily nudge', "
                + "'scheduled', NOW() + interval '5 minutes')");
        assertEquals(1, scalarInt("SELECT count(*) FROM scheduled_tasks WHERE id = '" + cronId
                + "'::uuid AND trigger_kind = 'cron' AND expires_at IS NULL"));
    }

    @Test
    void delay_once_without_expires_at_is_rejected() {
        UUID id = UUID.randomUUID();
        assertThrows(SQLException.class, () -> execute(
                "INSERT INTO scheduled_tasks (id, workspace_id, user_id, trigger_kind, timezone, "
                        + "target_kind, payload, status, next_fire_at) VALUES ('" + id + "'::uuid, '"
                        + workspaceId + "'::uuid, '" + userId + "'::uuid, 'delay_once', 'UTC', "
                        + "'job_dispatch', '{\"command\":\"echo\"}'::jsonb, 'scheduled', NOW())"),
                "ck_scheduled_tasks_expires_at must reject delay_once without expires_at");
    }

    @Test
    void cron_with_expires_at_is_rejected() {
        UUID id = UUID.randomUUID();
        assertThrows(SQLException.class, () -> execute(
                "INSERT INTO scheduled_tasks (id, workspace_id, user_id, trigger_kind, cron_expr, "
                        + "timezone, target_kind, payload, status, next_fire_at, expires_at) VALUES ('"
                        + id + "'::uuid, '" + workspaceId + "'::uuid, '" + userId + "'::uuid, 'cron', "
                        + "'*/5 * * * *', 'UTC', 'job_dispatch', '{\"command\":\"echo\"}'::jsonb, "
                        + "'scheduled', NOW(), NOW() + interval '1 hour')"),
                "ck_scheduled_tasks_expires_at must reject cron with expires_at");
    }

    @Test
    void job_dispatch_with_session_target_is_rejected() {
        UUID id = UUID.randomUUID();
        assertThrows(SQLException.class, () -> execute(
                "INSERT INTO scheduled_tasks (id, workspace_id, user_id, trigger_kind, timezone, "
                        + "target_kind, target_session_id, payload, status, next_fire_at) VALUES ('"
                        + id + "'::uuid, '" + workspaceId + "'::uuid, '" + userId + "'::uuid, "
                        + "'delay_once', 'UTC', 'job_dispatch', '" + sessionId + "'::uuid, "
                        + "'{\"command\":\"echo\"}'::jsonb, 'scheduled', NOW(), NOW() + interval '1 hour')"),
                "ck_scheduled_tasks_session_target must reject job_dispatch referencing a session");
    }

    @Test
    void job_dispatch_with_prompt_is_rejected() {
        UUID id = UUID.randomUUID();
        assertThrows(SQLException.class, () -> execute(
                "INSERT INTO scheduled_tasks (id, workspace_id, user_id, trigger_kind, timezone, "
                        + "target_kind, prompt, payload, status, next_fire_at) VALUES ('" + id
                        + "'::uuid, '" + workspaceId + "'::uuid, '" + userId + "'::uuid, 'delay_once', "
                        + "'UTC', 'job_dispatch', 'prompt', '{\"command\":\"echo\"}'::jsonb, "
                        + "'scheduled', NOW(), NOW() + interval '1 hour')"),
                "ck_scheduled_tasks_session_target must reject job_dispatch carrying a prompt");
    }

    @Test
    void session_wakeup_without_prompt_is_rejected() {
        UUID id = UUID.randomUUID();
        assertThrows(SQLException.class, () -> execute(
                "INSERT INTO scheduled_tasks (id, workspace_id, user_id, trigger_kind, cron_expr, "
                        + "timezone, target_kind, target_session_id, payload, status, next_fire_at) "
                        + "VALUES ('" + id + "'::uuid, '" + workspaceId + "'::uuid, '" + userId
                        + "'::uuid, 'cron', '*/5 * * * *', 'UTC', 'session_wakeup', '" + sessionId
                        + "'::uuid', '{}'::jsonb, 'scheduled', NOW())"),
                "ck_scheduled_tasks_prompt must reject session_wakeup without prompt");
    }

    @Test
    void unknown_status_value_is_rejected() {
        UUID id = UUID.randomUUID();
        assertThrows(SQLException.class, () -> execute(
                "INSERT INTO scheduled_tasks (id, workspace_id, user_id, trigger_kind, timezone, "
                        + "target_kind, payload, status, next_fire_at) VALUES ('" + id + "'::uuid, '"
                        + workspaceId + "'::uuid, '" + userId + "'::uuid, 'delay_once', 'UTC', "
                        + "'job_dispatch', '{\"command\":\"echo\"}'::jsonb, 'queued', NOW(), "
                        + "NOW() + interval '1 hour')"),
                "ck_scheduled_tasks_status must reject unknown status values");
    }

    @Test
    void v60_creator_principal_column_fk_and_partial_index_applied() throws SQLException {
        assertEquals(1, scalarInt(
                "SELECT count(*) FROM flyway_schema_history WHERE version = '1' AND success = true"),
                "V1 baseline must be recorded as applied");
        assertEquals("uuid", scalarString(
                "SELECT data_type FROM information_schema.columns WHERE table_schema = 'public' "
                        + "AND table_name = 'scheduled_tasks' AND column_name = 'agent_principal_id'"));
        assertEquals("YES", scalarString(
                "SELECT is_nullable FROM information_schema.columns WHERE table_schema = 'public' "
                        + "AND table_name = 'scheduled_tasks' AND column_name = 'agent_principal_id'"),
                "creator principal is optional (human creation keeps the column NULL)");
        assertEquals(1, scalarInt(
                "SELECT count(*) FROM pg_constraint conf "
                        + "JOIN pg_attribute src ON src.attrelid = conf.conrelid "
                        + "AND src.attnum = ANY (conf.conkey) "
                        + "WHERE conf.contype = 'f' "
                        + "AND conf.conrelid = 'scheduled_tasks'::regclass "
                        + "AND conf.confrelid = 'agent_principals'::regclass "
                        + "AND src.attname = 'agent_principal_id' "
                        + "AND conf.confdeltype = 'n'"),
                "creator principal FK must be ON DELETE SET NULL (confdeltype 'n')");
        String indexDef = scalarString(
                "SELECT indexdef FROM pg_indexes WHERE schemaname = 'public' "
                        + "AND indexname = 'idx_scheduled_tasks_creator_principal'");
        assertTrue(indexDef.contains("(agent_principal_id, created_at DESC)"),
                "creator principal index must lead with (agent_principal_id, created_at DESC): " + indexDef);
        assertTrue(indexDef.contains("WHERE (agent_principal_id IS NOT NULL)"),
                "creator principal index must be partial on agent_principal_id IS NOT NULL: " + indexDef);
    }

    @Test
    void v60_deleting_agent_principal_sets_creator_column_null_and_keeps_task() throws SQLException {
        UUID principalId = UUID.randomUUID();
        // V247: agent_owner_user_id is NOT NULL and must reference an ACTIVE human. The owner
        // here is the same fixture user (status defaults to ACTIVE).
        execute("INSERT INTO agent_principals (id, name, created_by_user_id, agent_owner_user_id)"
                + " VALUES ('" + principalId + "'::uuid, 'v60-agent', '" + userId + "'::uuid, '"
                + userId + "'::uuid)");
        UUID taskId = UUID.randomUUID();
        execute("INSERT INTO scheduled_tasks (id, workspace_id, user_id, agent_principal_id, "
                + "trigger_kind, cron_expr, timezone, target_kind, target_session_id, prompt, status, "
                + "next_fire_at) VALUES ('" + taskId + "'::uuid, '" + workspaceId + "'::uuid, '"
                + userId + "'::uuid, '" + principalId + "'::uuid, 'cron', '*/5 * * * *', 'UTC', "
                + "'session_wakeup', '" + sessionId + "'::uuid, 'agent task', 'scheduled', "
                + "NOW() + interval '5 minutes')");
        assertEquals(1, scalarInt("SELECT count(*) FROM scheduled_tasks WHERE id = '" + taskId
                + "'::uuid AND agent_principal_id = '" + principalId + "'::uuid"));

        execute("DELETE FROM agent_principals WHERE id = '" + principalId + "'::uuid");

        assertEquals(1, scalarInt("SELECT count(*) FROM scheduled_tasks WHERE id = '" + taskId
                + "'::uuid AND agent_principal_id IS NULL"),
                "principal deletion must SET NULL on the creator column and keep the task row");
    }

    /**
     * D-1706 ③ / task-56: V171 relaxes {@code next_fire_at} to nullable, and the nullable shape is
     * actually insertable for a row that is otherwise a legal scheduled task. The insert is the real
     * assertion: a CHECK that accidentally forbade NULL here would make stage two's event rows
     * unrepresentable, and this is the only place a NOT NULL/CHECK mistake shows up as a DB error
     * rather than as a quietly-skipped row in the scan.
     */
    @Test
    void v171_next_fire_at_is_nullable_and_accepts_a_null_row() throws SQLException {
        assertEquals(1, scalarInt(
                "SELECT count(*) FROM flyway_schema_history WHERE version = '1' AND success = true"),
                "V1 baseline must be recorded as applied");
        assertEquals("YES", scalarString(
                "SELECT is_nullable FROM information_schema.columns WHERE table_schema = 'public' "
                        + "AND table_name = 'scheduled_tasks' AND column_name = 'next_fire_at'"),
                "V171 must DROP the V58 NOT NULL on next_fire_at");
        // No CHECK may tie next_fire_at to a non-null value: that would forbid the null rows this
        // migration exists to allow (and would make the null-path tests below impossible to write).
        assertEquals(0, scalarInt(
                "SELECT count(*) FROM pg_constraint conf "
                        + "JOIN pg_attribute att ON att.attrelid = conf.conrelid "
                        + "AND att.attnum = ANY (conf.conkey) "
                        + "WHERE conf.contype = 'c' "
                        + "AND conf.conrelid = 'scheduled_tasks'::regclass "
                        + "AND att.attname = 'next_fire_at'"),
                "no CHECK constraint may constrain next_fire_at on its own");

        UUID nullTaskId = UUID.randomUUID();
        // interval is the shape that is legal without a cron_expr and without an expires_at,
        // so it isolates "next_fire_at IS NULL" as the only unusual column.
        execute("INSERT INTO scheduled_tasks (id, workspace_id, user_id, trigger_kind, "
                + "interval_seconds, timezone, target_kind, target_session_id, prompt, status) "
                + "VALUES ('" + nullTaskId + "'::uuid, '" + workspaceId + "'::uuid, '"
                + userId + "'::uuid, 'interval', 60, 'UTC', 'session_wakeup', '" + sessionId
                + "'::uuid, 'no scheduled instant', 'scheduled')");
        assertEquals(0, scalarInt("SELECT count(*) FROM scheduled_tasks WHERE id = '" + nullTaskId
                + "'::uuid AND next_fire_at IS NOT NULL"),
                "the nullable row really carries NULL next_fire_at");
        assertEquals(1, scalarInt(
                "SELECT count(*) FROM scheduled_tasks WHERE id = '" + nullTaskId + "'::uuid"),
                "a NULL next_fire_at row is insertable");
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
