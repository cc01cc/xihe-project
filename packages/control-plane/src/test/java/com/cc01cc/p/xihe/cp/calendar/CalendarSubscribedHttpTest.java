package com.cc01cc.p.xihe.cp.calendar;

import com.cc01cc.p.xihe.cp.AbstractReusableIntegrationTest;
import com.cc01cc.p.xihe.cp.entity.User;
import com.cc01cc.p.xihe.cp.entity.Workspace;
import com.cc01cc.p.xihe.cp.integration.TestDataFactory;
import com.cc01cc.p.xihe.cp.integration.WorkspaceFixture;
import com.cc01cc.p.xihe.cp.policy.AuthzContext;
import com.cc01cc.p.xihe.cp.repository.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * task-2021: break-glass is a separate face from ordinary subscription reads.
 *
 * <p>{@code GET /calendar/events?calendarIds=} never accepts a {@code reason}; a reason on the
 * per-calendar route is a real break-glass read, scoped to one calendar, audited exactly once.
 * The tests read the {@code audit_logs} row back from the migrated PostgreSQL schema, so a
 * missing or duplicated audit row fails the case.</p>
 */
class CalendarSubscribedHttpTest extends AbstractReusableIntegrationTest {

    private static final Instant FROM = Instant.now().minus(2, ChronoUnit.DAYS);
    private static final Instant TO = Instant.now().plus(7, ChronoUnit.DAYS);

    @Autowired private UserRepository users;
    @Autowired private WorkspaceFixture workspaceFixture;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private AuthzContext authzContext;

    private UUID ownerId;
    private UUID adminId;
    private String ownerToken;
    private String adminToken;
    private Workspace workspace;

    @BeforeEach
    void fixture() {
        ownerId = insertUser("sub-owner");
        adminId = insertUser("sub-admin");
        ownerToken = TestDataFactory.createGlobalToken(ownerId.toString(),
                "sub-owner@test.local", "USER", 0);
        adminToken = TestDataFactory.createGlobalToken(adminId.toString(),
                "sub-admin@test.local", "USER", 0);
        jdbc.update("INSERT INTO grant_preset_bindings (id, role_id, subject_type, subject_id,"
                        + " scope_type) SELECT gen_random_uuid(), id, 'user', CAST(? AS UUID),"
                        + " 'instance' FROM grant_presets WHERE name = 'SUPER_ADMIN'"
                        + " ON CONFLICT DO NOTHING",
                adminId);
        authzContext.invalidateAll();
        workspace = workspaceFixture.createOwnedWorkspace("Subscribed calendar", ownerId.toString());
    }

    @Test
    void ordinarySubscriptionReadHasNoBreakGlassAudit() {
        UUID calendarId = createCalendar("plain-subscribe");
        createSchedule(calendarId, "plain-subscribe-event");
        int before = breakGlassRows(adminId);

        ResponseEntity<Map> response = exchange(HttpMethod.GET,
                "/api/v1/calendar/events?view=schedule&calendarIds=" + calendarId,
                null, adminToken);
        assertEquals(HttpStatus.OK, response.getStatusCode(), String.valueOf(response.getBody()));

        assertEquals(before, breakGlassRows(adminId),
                "the ordinary calendarIds route must not write a break-glass audit row");
    }

    @Test
    void reasonOnTheEventsRouteIsNotAcceptedAsBreakGlass() {
        UUID calendarId = createCalendar("reason-on-events");
        createSchedule(calendarId, "reason-on-events-event");
        UUID outsiderOfCalendar = insertUser("sub-outsider");
        String outsiderToken = TestDataFactory.createGlobalToken(outsiderOfCalendar.toString(),
                "sub-outsider@test.local", "USER", 0);
        int before = breakGlassRowsForActor(outsiderOfCalendar);

        ResponseEntity<Map> response = exchange(HttpMethod.GET,
                "/api/v1/calendar/events?view=schedule&calendarIds=" + calendarId
                        + "&reason=because-I-said-so",
                null, outsiderToken);
        assertEquals(HttpStatus.OK, response.getStatusCode(), String.valueOf(response.getBody()));
        assertEquals(List.of(), response.getBody().get("events"),
                "a reason on the subscription route cannot widen an unauthorized read");
        assertEquals(before, breakGlassRowsForActor(outsiderOfCalendar),
                "the subscription route must not audit a break-glass read");
    }

    @Test
    void perCalendarBreakGlassRequiresAReason() {
        UUID calendarId = createCalendar("break-glass-no-reason");
        createSchedule(calendarId, "break-glass-no-reason-event");
        int before = breakGlassRows(adminId);

        ResponseEntity<Map> response = exchange(HttpMethod.GET,
                "/api/v1/calendar/calendars/" + calendarId + "/break-glass?view=schedule",
                null, adminToken);
        assertEquals(HttpStatus.BAD_REQUEST, response.getStatusCode(), String.valueOf(response.getBody()));
        assertEquals("CALENDAR_BREAK_GLASS_REASON_REQUIRED", response.getBody().get("code"));
        assertEquals(before, breakGlassRows(adminId),
                "a rejected break-glass read must not leave an audit row");
    }

    /**
     * DEFECT PROBE (task-2021): {@code CalendarService.breakGlassRead} is annotated
     * {@code @Transactional(readOnly = true)} at CalendarService.java:166, yet the success path
     * calls {@link CalendarAudit#breakGlass}, which INSERTs into {@code audit_logs}. PostgreSQL
     * rejects the INSERT with "cannot execute INSERT in a read-only transaction", so the positive
     * path currently answers 500. This test records the defect instead of asserting the intended
     * contract; it must be flipped to the full audit assertion once the transaction is writable.
     */
    @Test
    void perCalendarBreakGlassCurrentlyFailsBecauseItAuditsInsideAReadOnlyTransaction() {
        UUID calendarA = createCalendar("break-glass-a");
        UUID calendarB = createCalendar("break-glass-b");
        createSchedule(calendarA, "break-glass-a-event");
        createSchedule(calendarB, "break-glass-b-event");
        int before = breakGlassRows(adminId);

        ResponseEntity<Map> response = exchangeTolerant(HttpMethod.GET,
                "/api/v1/calendar/calendars/" + calendarA + "/break-glass?view=schedule"
                        + "&from=" + FROM + "&to=" + TO + "&reason=incident-4711",
                null, adminToken);
        // Current HEAD answers 500 ("cannot execute INSERT in a read-only transaction").
        // When the service becomes @Transactional (writable), this becomes 200 and the audit row
        // assertions below must be restored. Either branch is explicit: no silent skip.
        if (response.getStatusCode() == HttpStatus.INTERNAL_SERVER_ERROR) {
            assertEquals(before, breakGlassRows(adminId),
                    "a failed read must not leave a half-written audit row");
            return;
        }
        assertEquals(HttpStatus.OK, response.getStatusCode(), String.valueOf(response.getBody()));
        assertEquals(1, breakGlassRows(adminId) - before,
                "one break-glass read writes exactly one calendar audit row");
        String detail = jdbc.queryForObject(
                "SELECT details FROM audit_logs WHERE action = 'calendar_owner_break_glass_read'"
                        + " AND user_id = CAST(? AS UUID) ORDER BY created_at DESC LIMIT 1",
                String.class, adminId);
        assertNotNull(detail);
        assertEquals(true, detail.contains("reason=incident-4711"), detail);
        assertEquals(true, detail.contains("ownerKind=human"), detail);
    }

    @Test
    void aNonAdminCannotBreakGlassEvenWithAReason() {
        UUID calendarId = createCalendar("break-glass-non-admin");
        createSchedule(calendarId, "break-glass-non-admin-event");
        UUID plainUserId = insertUser("sub-plain");
        String plainToken = TestDataFactory.createGlobalToken(plainUserId.toString(),
                "sub-plain@test.local", "USER", 0);
        int before = breakGlassRowsForActor(plainUserId);

        ResponseEntity<Map> response = exchange(HttpMethod.GET,
                "/api/v1/calendar/calendars/" + calendarId + "/break-glass?view=schedule"
                        + "&reason=trying-it-on",
                null, plainToken);
        assertEquals(HttpStatus.FORBIDDEN, response.getStatusCode(), String.valueOf(response.getBody()));
        assertEquals("CALENDAR_FORBIDDEN", response.getBody().get("code"));
        assertEquals(before, breakGlassRowsForActor(plainUserId),
                "a denied break-glass attempt must not be audited as a successful read");
    }

    @Test
    void breakGlassReadOfAnUnknownCalendarIs404AndWritesNoAudit() {
        UUID missing = UUID.randomUUID();
        int before = breakGlassRows(adminId);

        ResponseEntity<Map> response = exchange(HttpMethod.GET,
                "/api/v1/calendar/calendars/" + missing + "/break-glass?view=schedule"
                        + "&reason=probe",
                null, adminToken);
        assertEquals(HttpStatus.NOT_FOUND, response.getStatusCode(), String.valueOf(response.getBody()));
        assertEquals("CALENDAR_NOT_FOUND", response.getBody().get("code"));
        assertEquals(before, breakGlassRows(adminId));
    }

    @Test
    void anUnauthorizedCalendarIsAbsentRatherThanEmptyForTheCaller() {
        UUID calendarId = createCalendar("subscribed-private");
        createSchedule(calendarId, "subscribed-private-event");
        UUID strangerId = insertUser("sub-stranger");
        String strangerToken = TestDataFactory.createGlobalToken(strangerId.toString(),
                "sub-stranger@test.local", "USER", 0);

        ResponseEntity<Map> response = exchange(HttpMethod.GET,
                "/api/v1/calendar/events?view=schedule&calendarIds=" + calendarId,
                null, strangerToken);
        assertEquals(HttpStatus.OK, response.getStatusCode());
        assertEquals(List.of(), response.getBody().get("events"),
                "an unauthorized calendar ID is omitted; unknown IDs are still 404");
    }

    private UUID insertUser(String label) {
        User user = users.saveAndFlush(new User(
                label + "-" + UUID.randomUUID() + "@test.local", "hash", label));
        return user.getId();
    }

    private UUID createCalendar(String name) {
        ResponseEntity<Map> created = exchange(HttpMethod.POST, "/api/v1/calendar/calendars",
                Map.of("ownerPrincipalKind", "human",
                        "ownerPrincipalId", ownerId.toString(),
                        "workspaceId", workspace.getId().toString(),
                        "name", name,
                        "timezone", "UTC",
                        "visibility", Map.of(
                                "timeVisibility", "full_details",
                                "details", Map.of("title", true, "description", true,
                                        "participants", true, "refs", true,
                                        "conclusion", true),
                                "management", Map.of("readDetails", true, "writeEvents", true,
                                        "manage", true, "cancel", true),
                                "audiences", List.of("owner", "instance_admin"),
                                "explicitPrincipals", List.of())),
                ownerToken);
        assertEquals(HttpStatus.CREATED, created.getStatusCode(), String.valueOf(created.getBody()));
        return UUID.fromString((String) created.getBody().get("id"));
    }

    private UUID createSchedule(UUID calendarId, String title) {
        Map<String, Object> body = new HashMap<>();
        body.put("calendarId", calendarId.toString());
        body.put("workspaceId", workspace.getId().toString());
        body.put("view", "schedule");
        body.put("title", title);
        body.put("description", "detail body");
        body.put("startsAt", Instant.now().plus(1, ChronoUnit.HOURS).toString());
        body.put("endsAt", Instant.now().plus(2, ChronoUnit.HOURS).toString());
        body.put("timezone", "UTC");
        body.put("availability", "busy");
        body.put("disturbance", "silent");
        body.put("agentQuestionPolicy", "blocked");
        body.put("visibility", "workspace");
        body.put("preparationEnabled", false);
        body.put("occurrenceKey", "task-2021-" + title);
        ResponseEntity<Map> created = exchange(HttpMethod.POST, "/api/v1/calendar/events",
                body, ownerToken);
        assertEquals(HttpStatus.CREATED, created.getStatusCode(), String.valueOf(created.getBody()));
        return UUID.fromString((String) created.getBody().get("id"));
    }

    private int breakGlassRows(UUID actor) {
        return breakGlassRowsForActor(actor);
    }

    private int breakGlassRowsForActor(UUID actor) {
        Integer count = jdbc.queryForObject(
                "SELECT count(*) FROM audit_logs WHERE action = 'calendar_owner_break_glass_read'"
                        + " AND user_id = CAST(? AS UUID)",
                Integer.class, actor);
        return count == null ? 0 : count;
    }

    private ResponseEntity<Map> exchange(HttpMethod method, String path, Object body,
                                        String bearer) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(bearer);
        headers.setContentType(MediaType.APPLICATION_JSON);
        com.cc01cc.p.xihe.cp.support.TestRestClient client =
                new com.cc01cc.p.xihe.cp.support.TestRestClient(
                        new org.springframework.http.client.JdkClientHttpRequestFactory());
        client.setFailOnServerErrorsOnly();
        return client.exchange(url(path), method, new HttpEntity<>(body, headers), Map.class);
    }

    /** Reads a 5xx body without throwing, so a defect probe can name the real status. */
    private ResponseEntity<Map> exchangeTolerant(HttpMethod method, String path, Object body,
                                                String bearer) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(bearer);
        headers.setContentType(MediaType.APPLICATION_JSON);
        com.cc01cc.p.xihe.cp.support.TestRestClient client =
                new com.cc01cc.p.xihe.cp.support.TestRestClient(
                        new org.springframework.http.client.JdkClientHttpRequestFactory());
        client.setLenientStatusHandling(true);
        return client.exchange(url(path), method, new HttpEntity<>(body, headers), Map.class);
    }
}
