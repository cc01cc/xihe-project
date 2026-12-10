package com.cc01cc.p.xihe.cp.migration;

import com.cc01cc.p.xihe.cp.integration.TestDatabaseProvider;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * V238: an actual occurrence may carry {@code system_observed}; only
 * {@code human_confirmed} carries the human-presence metadata.
 */
class CalendarActualSourceMigrationPostgresTest {

    private static TestDatabaseProvider.DatabaseRef database;
    private static JdbcTemplate jdbc;

    @BeforeAll
    static void migrate() {
        database = TestDatabaseProvider.emptyDatabase("calendar238");
        Flyway.configure()
                .dataSource(database.jdbcUrl(), database.username(), database.password())
                .locations("classpath:db/migration")
                .load()
                .migrate();
        jdbc = new JdbcTemplate(new DriverManagerDataSource(
                database.jdbcUrl(), database.username(), database.password()));
    }

    @Test
    void systemObservedActualPassesTheDatabaseShapeWithoutConfirmationMetadata() {
        UUID user = UUID.randomUUID();
        UUID workspace = UUID.randomUUID();
        UUID event = UUID.randomUUID();
        jdbc.update("INSERT INTO users (id, email, password_hash, username, status)"
                        + " VALUES (?, ?, 'x', ?, 'ACTIVE')",
                user, "calendar238-" + user + "@test.local",
                "calendar238-" + user.toString().substring(0, 8));
        jdbc.update("INSERT INTO workspaces (id, name) VALUES (?, ?)",
                workspace, "calendar238-" + workspace);
        UUID calendar = UUID.randomUUID();
        jdbc.update("INSERT INTO calendars (id, owner_principal_kind, owner_principal_id,"
                        + " name, timezone, visibility_default, is_default)"
                        + " VALUES (?, 'human', ?, 'Test Calendar', 'UTC', '{}'::jsonb, true)",
                calendar, user);
        jdbc.update("INSERT INTO calendar_events (id, calendar_id, workspace_id, owner_user_id,"
                        + " creator_type, created_by_user_id, view_kind, status, title,"
                        + " starts_at, ends_at, timezone, availability, disturbance,"
                        + " agent_question_policy, occurrence_key, actual_source)"
                        + " VALUES (?, ?, ?, ?, 'human', ?, 'actual', 'confirmed',"
                        + " 'system observed', now() + interval '1 minute',"
                        + " now() + interval '31 minutes', 'UTC',"
                        + " 'busy', 'async', 'blocked', ?, 'system_observed')",
                event, calendar, workspace, user, user, "system:" + event);

        assertEquals("system_observed", jdbc.queryForObject(
                "SELECT actual_source FROM calendar_events WHERE id = ?",
                String.class, event));
    }
}
