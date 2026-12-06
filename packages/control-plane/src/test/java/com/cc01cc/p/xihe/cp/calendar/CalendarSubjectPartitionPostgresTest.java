package com.cc01cc.p.xihe.cp.calendar;

import com.cc01cc.p.xihe.cp.integration.TestDatabaseProvider;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationVersion;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * task-1920: V277 must add the subject partition without breaking existing occurrence uniqueness.
 *
 * <p>Replays V276 -> V277 on a real PostgreSQL database. The assertions read the persisted
 * constraint names and insert real rows: A/B may share the same calendar and occurrence key,
 * while a repeated subject-null occurrence is still rejected.</p>
 */
class CalendarSubjectPartitionPostgresTest {

    private static JdbcTemplate jdbc;
    private static UUID human;
    private static UUID agent;
    private static UUID calendar;

    @BeforeAll
    static void migrateThenSeed() {
        TestDatabaseProvider.DatabaseRef database =
                TestDatabaseProvider.emptyDatabase("calendar1920");
        migrate(database, "276");
        jdbc = new JdbcTemplate(new DriverManagerDataSource(
                database.jdbcUrl(), database.username(), database.password()));
        human = insertHuman("calendar1920-human");
        agent = insertAgent(human, "calendar1920-agent");
        calendar = insertCalendar(agent);
        migrate(database, null);
    }

    @Test
    void subjectColumnAndUniqueIndexExist() {
        assertEquals(1, jdbc.queryForObject(
                "SELECT count(*) FROM information_schema.columns"
                        + " WHERE table_name = 'calendar_events'"
                        + " AND column_name = 'subject_user_id'",
                Integer.class));
        assertEquals(1, jdbc.queryForObject(
                "SELECT count(*) FROM pg_indexes"
                        + " WHERE tablename = 'calendar_events'"
                        + " AND indexname = 'uq_calendar_events_occurrence'",
                Integer.class));
    }

    @Test
    void twoSubjectsCanShareOneOccurrenceKeyOnTheSameCalendar() {
        UUID subjectA = insertHuman("calendar1920-subject-a");
        UUID subjectB = insertHuman("calendar1920-subject-b");
        insertEvent(UUID.randomUUID(), calendar, human, subjectA, agent, "shared-key");
        insertEvent(UUID.randomUUID(), calendar, human, subjectB, agent, "shared-key");
    }

    @Test
    void duplicateSubjectNullRowsStillConflictOnTheOwnerPartition() {
        insertEvent(UUID.randomUUID(), calendar, human, null, agent, "null-key");
        assertThrows(Exception.class, () -> insertEvent(
                UUID.randomUUID(), calendar, human, null, agent, "null-key"));
    }

    @Test
    void subjectRowAndTheSubjectNullRowAreDistinctPartitions() {
        UUID subject = insertHuman("calendar1920-null-subject");
        insertEvent(UUID.randomUUID(), calendar, human, null, agent, "partition-key");
        insertEvent(UUID.randomUUID(), calendar, human, subject, agent, "partition-key");
    }

    @Test
    void duplicateRowsWithinOneSubjectAreRejected() {
        UUID subject = insertHuman("calendar1920-duplicate-subject");
        insertEvent(UUID.randomUUID(), calendar, human, subject, agent, "duplicate-key");
        assertThrows(Exception.class, () -> insertEvent(
                UUID.randomUUID(), calendar, human, subject, agent, "duplicate-key"));
    }

    private static void migrate(TestDatabaseProvider.DatabaseRef database, String target) {
        var configuration = Flyway.configure()
                .dataSource(database.jdbcUrl(), database.username(), database.password())
                .locations("classpath:db/migration");
        if (target != null) {
            configuration.target(MigrationVersion.fromVersion(target));
        }
        configuration.load().migrate();
    }

    private static UUID insertHuman(String label) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO users (id, email, password_hash, username, status)"
                        + " VALUES (?, ?, 'x', ?, 'ACTIVE')",
                id, label + "@test.local", label);
        return id;
    }

    private static UUID insertAgent(UUID owner, String label) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO agent_principals (id, name, created_by_user_id,"
                        + " agent_owner_user_id, data_partition)"
                        + " VALUES (?, ?, ?, ?, 'acting_user')",
                id, label, owner, owner);
        return id;
    }

    private static UUID insertCalendar(UUID agentId) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO calendars (id, owner_principal_kind, owner_principal_id,"
                        + " name, timezone, visibility_default, status, is_default)"
                        + " VALUES (?, 'agent', ?, 'Agent calendar', 'UTC', ?::jsonb,"
                        + " 'active', true)",
                id, agentId, """
                        {"timeVisibility":"busy_only",
                         "details":{"title":false,"description":false,"participants":false,
                                    "refs":false,"conclusion":false},
                         "management":{"readDetails":false,"writeEvents":false,
                                       "manage":false,"cancel":false},
                         "audiences":["owner","instance_admin"],
                         "explicitPrincipals":[]}
                        """);
        return id;
    }

    private static void insertEvent(UUID id, UUID calendarId, UUID owner, UUID subject,
                                     UUID creatorAgent, String occurrenceKey) {
        jdbc.update("INSERT INTO calendar_events (id, calendar_id, owner_user_id,"
                        + " subject_user_id, creator_type, created_by_agent_principal_id,"
                        + " view_kind, status, title, starts_at, ends_at, timezone,"
                        + " availability, disturbance, agent_question_policy, occurrence_key)"
                        + " VALUES (?, ?, ?, ?, 'agent', ?, 'schedule', 'proposed', 'Plan',"
                        + " now() + interval '1 hour', now() + interval '2 hours', 'UTC',"
                        + " 'busy', 'async', 'blocked', ?)",
                id, calendarId, owner, subject, creatorAgent, occurrenceKey);
    }
}
