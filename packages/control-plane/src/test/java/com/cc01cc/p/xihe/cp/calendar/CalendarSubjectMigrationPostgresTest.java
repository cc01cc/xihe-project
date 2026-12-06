package com.cc01cc.p.xihe.cp.calendar;

import com.cc01cc.p.xihe.cp.integration.TestDatabaseProvider;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationVersion;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.time.Instant;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * task-1856: calendars become first-class and every occurrence has a calendar id.
 *
 * <p>This replays V251 -> V252 on an empty PostgreSQL database. The pre-migration fixtures have
 * to exist before V252 so the assertions exercise the real backfill, not a test that inserts its
 * own calendars after the migration already succeeded. The same database also checks the
 * persisted owner-match and non-null constraints.</p>
 */
class CalendarSubjectMigrationPostgresTest {

    private static JdbcTemplate jdbc;
    private static UUID activeHuman;
    private static UUID activeAgent;
    private static UUID disabledAgent;
    private static UUID humanEvent;
    private static UUID agentEvent;
    private static UUID disabledAgentEvent;
    private static UUID privateEvent;

    @BeforeAll
    static void seedLegacyRowsThenMigrate() {
        TestDatabaseProvider.DatabaseRef database =
                TestDatabaseProvider.emptyDatabase("calendar1856");
        migrate(database, "251");
        jdbc = new JdbcTemplate(new DriverManagerDataSource(
                database.jdbcUrl(), database.username(), database.password()));

        activeHuman = insertHuman("calendar1856-human");
        activeAgent = insertAgent(activeHuman, "calendar1856-agent", null);
        disabledAgent = insertAgent(activeHuman, "calendar1856-disabled-agent", Instant.now());

        humanEvent = insertLegacyEvent(activeHuman, "human", null,
                "legacy-human:" + activeHuman);
        agentEvent = insertLegacyEvent(activeHuman, "agent", activeAgent,
                "legacy-agent:" + activeAgent);
        disabledAgentEvent = insertLegacyEvent(activeHuman, "agent", disabledAgent,
                "legacy-disabled-agent:" + disabledAgent);
        privateEvent = insertLegacyEvent(activeHuman, "human", null,
                "legacy-private:" + activeHuman, "private");

        migrate(database, null);
    }

    @Test
    void backfillCreatesDefaultCalendarsAndKeepsAgentOccurrenceWithItsAgent() {
        UUID humanCalendar = defaultCalendar(CalendarSubject.OWNER_HUMAN, activeHuman);
        UUID agentCalendar = defaultCalendar(CalendarSubject.OWNER_AGENT, activeAgent);

        assertEquals(humanCalendar, calendarId(humanEvent));
        assertEquals(agentCalendar, calendarId(agentEvent));
        assertEquals(1, countDefaultCalendars(CalendarSubject.OWNER_HUMAN, activeHuman));
        assertEquals(1, countDefaultCalendars(CalendarSubject.OWNER_AGENT, activeAgent));
        assertEquals(1, countDefaultCalendars(CalendarSubject.OWNER_AGENT, disabledAgent),
                "a disabled Agent with historical occurrences still needs a calendar identity");
        assertEquals(defaultCalendar(CalendarSubject.OWNER_AGENT, disabledAgent),
                calendarId(disabledAgentEvent));
    }

    @Test
    void calendarEventRequiresCalendarIdAndMatchingOwner() {
        UUID human = insertHuman("calendar1856-event-human");
        UUID calendar = insertCalendar("human", human);
        UUID event = UUID.randomUUID();

        jdbc.update("INSERT INTO calendar_events (id, calendar_id, owner_user_id,"
                        + " creator_type, created_by_user_id, view_kind, status, title,"
                        + " starts_at, ends_at, timezone, availability, disturbance,"
                        + " agent_question_policy, occurrence_key)"
                        + " VALUES (?, ?, ?, 'human', ?, 'schedule', 'accepted', 'Planning',"
                        + " now() + interval '1 hour', now() + interval '2 hours', 'UTC',"
                        + " 'busy', 'async', 'blocked', ?)",
                event, calendar, human, human, "event:" + event);

        assertEquals(calendar, calendarId(event));

        assertThrows(Exception.class, () -> jdbc.update(
                "INSERT INTO calendar_events (id, calendar_id, owner_user_id,"
                        + " creator_type, created_by_user_id, view_kind, status, title,"
                        + " starts_at, ends_at, timezone, availability, disturbance,"
                        + " agent_question_policy, occurrence_key)"
                        + " VALUES (?, ?, ?, 'human', ?, 'schedule', 'accepted', 'Planning',"
                        + " now() + interval '1 hour', now() + interval '2 hours', 'UTC',"
                        + " 'busy', 'async', 'blocked', ?)",
                UUID.randomUUID(), calendar, UUID.randomUUID(), human,
                "wrong-owner:" + calendar));
    }

    @Test
    void calendarIdCannotBeNull() {
        UUID human = insertHuman("calendar1856-null-human");
        assertThrows(Exception.class, () -> jdbc.update(
                "INSERT INTO calendar_events (id, owner_user_id,"
                        + " creator_type, created_by_user_id, view_kind, status, title,"
                        + " starts_at, ends_at, timezone, availability, disturbance,"
                        + " agent_question_policy, occurrence_key)"
                        + " VALUES (?, ?, 'human', ?, 'schedule', 'accepted', 'Planning',"
                        + " now() + interval '1 hour', now() + interval '2 hours', 'UTC',"
                        + " 'busy', 'async', 'blocked', ?)",
                UUID.randomUUID(), human, human, "no-calendar:" + human));
    }

    @Test
    void privateLegacyEventBecomesBusyOnlyOverrideAndTheColumnIsGone() {
        Integer columnCount = jdbc.queryForObject(
                "SELECT count(*) FROM information_schema.columns"
                        + " WHERE table_name = 'calendar_events' AND column_name = 'visibility'",
                Integer.class);
        assertEquals(0, columnCount, "V270 must drop calendar_events.visibility");

        assertEquals(0, jdbc.queryForObject(
                "SELECT count(*) FROM calendar_events WHERE visibility_override IS NULL"
                        + " AND id = ?", Integer.class, privateEvent));
        String override = jdbc.queryForObject(
                "SELECT visibility_override::text FROM calendar_events WHERE id = ?",
                String.class, privateEvent);
        assertNotNull(override);
        assertTrue(override.contains("\"busy_only\""), override);
        assertTrue(override.contains("\"title\"") && override.contains("false"), override);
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

    private static UUID insertAgent(UUID owner, String label, Instant disabledAt) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO agent_principals (id, name, created_by_user_id,"
                        + " agent_owner_user_id, disabled_at)"
                        + " VALUES (?, ?, ?, ?, ?)",
                id, label, owner, owner,
                disabledAt == null ? null : java.sql.Timestamp.from(disabledAt));
        return id;
    }

    private static UUID insertLegacyEvent(UUID owner, String creatorType, UUID agent,
                                          String occurrenceKey) {
        return insertLegacyEvent(owner, creatorType, agent, occurrenceKey, "workspace");
    }

    private static UUID insertLegacyEvent(UUID owner, String creatorType, UUID agent,
                                          String occurrenceKey, String visibility) {
        UUID id = UUID.randomUUID();
        if (CalendarEvent.CREATOR_AGENT.equals(creatorType)) {
            jdbc.update("INSERT INTO calendar_events (id, owner_user_id, creator_type,"
                            + " created_by_agent_principal_id, view_kind, status, title,"
                            + " starts_at, ends_at, timezone, availability, disturbance,"
                            + " agent_question_policy, occurrence_key, visibility)"
                            + " VALUES (?, ?, 'agent', ?, 'schedule', 'accepted', 'Agent plan',"
                            + " now() + interval '1 hour', now() + interval '2 hours', 'UTC',"
                            + " 'busy', 'async', 'blocked', ?, ?)",
                    id, owner, agent, occurrenceKey, visibility);
        } else {
            jdbc.update("INSERT INTO calendar_events (id, owner_user_id, creator_type,"
                            + " created_by_user_id, view_kind, status, title,"
                            + " starts_at, ends_at, timezone, availability, disturbance,"
                            + " agent_question_policy, occurrence_key, visibility)"
                            + " VALUES (?, ?, 'human', ?, 'schedule', 'accepted', 'Human plan',"
                            + " now() + interval '1 hour', now() + interval '2 hours', 'UTC',"
                            + " 'busy', 'async', 'blocked', ?, ?)",
                    id, owner, owner, occurrenceKey, visibility);
        }
        return id;
    }

    private static UUID insertCalendar(String kind, UUID owner) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO calendars (id, owner_principal_kind, owner_principal_id,"
                        + " name, timezone, visibility_default, status, is_default)"
                        + " VALUES (?, ?, ?, 'Calendar', 'UTC', ?::jsonb, 'active', true)",
                id, kind, owner, CalendarDefaultJson.value());
        return id;
    }

    private static UUID defaultCalendar(String kind, UUID owner) {
        return jdbc.queryForObject(
                "SELECT id FROM calendars WHERE owner_principal_kind = ?"
                        + " AND owner_principal_id = ? AND is_default",
                UUID.class, kind, owner);
    }

    private static int countDefaultCalendars(String kind, UUID owner) {
        Integer count = jdbc.queryForObject(
                "SELECT count(*) FROM calendars WHERE owner_principal_kind = ?"
                        + " AND owner_principal_id = ? AND is_default",
                Integer.class, kind, owner);
        return count == null ? 0 : count;
    }

    private static UUID calendarId(UUID event) {
        UUID value = jdbc.queryForObject(
                "SELECT calendar_id FROM calendar_events WHERE id = ?", UUID.class, event);
        assertNotNull(value);
        return value;
    }

    private static final class CalendarDefaultJson {
        private static String value() {
            return """
                    {"timeVisibility":"busy_only",
                     "details":{"title":false,"description":false,"participants":false,
                                "refs":false,"conclusion":false},
                     "management":{"readDetails":false,"writeEvents":false,
                                   "manage":false,"cancel":false},
                     "audiences":["owner","instance_admin"],
                     "explicitPrincipals":[]}
                    """;
        }
    }
}
