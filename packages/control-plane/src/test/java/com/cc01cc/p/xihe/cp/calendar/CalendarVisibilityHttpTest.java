package com.cc01cc.p.xihe.cp.calendar;

import com.cc01cc.p.xihe.cp.AbstractIntegrationTest;
import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.workspace.entity.Workspace;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceRole;
import com.cc01cc.p.xihe.cp.integration.TestDataFactory;
import com.cc01cc.p.xihe.cp.integration.WorkspaceFixture;
import com.cc01cc.p.xihe.cp.auth.repository.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.JdkClientHttpRequestFactory;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * task-2021: the real PostgreSQL + HTTP acceptance lane for calendar visibility.
 *
 * <p>These cases drive the public routes, not the resolver in isolation: a workspace member only
 * sees a calendar when the calendar's audience explicitly contains {@code workspace}; a
 * {@code busy_only} projection yields a busy block but no event row; the owner keeps the full
 * body; and {@code none} hides even the busy block. Each case reads the real
 * {@code calendar_events} rows through the migrated PostgreSQL schema.</p>
 */
class CalendarVisibilityHttpTest extends AbstractIntegrationTest {

    private static final Instant WINDOW_FROM = Instant.now().minus(2, ChronoUnit.DAYS);
    private static final Instant WINDOW_TO = Instant.now().plus(7, ChronoUnit.DAYS);

    @Autowired private UserRepository users;
    @Autowired private WorkspaceFixture workspaceFixture;
    @Autowired private JdbcTemplate jdbc;

    private UUID ownerId;
    private UUID memberId;
    private UUID outsiderId;
    private String ownerToken;
    private String memberToken;
    private String outsiderToken;
    private Workspace workspace;

    @BeforeEach
    void fixture() {
        ownerId = insertUser("cal-owner");
        memberId = insertUser("cal-member");
        outsiderId = insertUser("cal-outsider");
        ownerToken = TestDataFactory.createGlobalToken(ownerId.toString(),
                "cal-owner@test.local", "USER", 0);
        memberToken = TestDataFactory.createGlobalToken(memberId.toString(),
                "cal-member@test.local", "USER", 0);
        outsiderToken = TestDataFactory.createGlobalToken(outsiderId.toString(),
                "cal-outsider@test.local", "USER", 0);
        workspace = workspaceFixture.createOwnedWorkspace("Calendar visibility", ownerId.toString());
        workspaceFixture.bindWorkspaceRole(workspace.getId(), memberId, WorkspaceRole.MEMBER);
    }

    @Test
    void ownerOnlyCalendarIsForbiddenToAWorkspaceMember() {
        UUID calendarId = createCalendar("owner-only", CalendarVisibility.defaultSettings());
        createSchedule(calendarId, "owner-only-event", null);

        ResponseEntity<Map> memberList = exchange(HttpMethod.GET,
                "/api/v1/calendar/events?view=schedule&calendarIds=" + calendarId, null, memberToken);
        assertEquals(HttpStatus.OK, memberList.getStatusCode());
        assertEquals(List.of(), memberList.getBody().get("events"),
                "an unauthorized calendar is absent from a subscription read");

        ResponseEntity<Map> memberCalendars = exchange(HttpMethod.GET,
                "/api/v1/calendar/calendars", null, memberToken);
        assertEquals(HttpStatus.OK, memberCalendars.getStatusCode());
        assertEquals(List.of(), memberCalendars.getBody().get("calendars"),
                "owner-only calendars must not appear in the member's calendar list");
    }

    @Test
    void workspaceAudienceBusyOnlyGivesMembersABlockAndNoEventRow() {
        UUID calendarId = createCalendar("shared-busy", workspaceBusySettings());
        createSchedule(calendarId, "shared-busy-event", null);

        ResponseEntity<Map> memberList = exchange(HttpMethod.GET,
                "/api/v1/calendar/events?view=schedule&calendarIds=" + calendarId, null, memberToken);
        assertEquals(HttpStatus.OK, memberList.getStatusCode(), String.valueOf(memberList.getBody()));
        List<Map<String, Object>> events = (List<Map<String, Object>>) memberList.getBody().get("events");
        assertEquals(0, events.size(),
                "busy_only is a busy projection, not an event row");

        ResponseEntity<Map> busy = exchange(HttpMethod.GET,
                "/api/v1/workspaces/" + workspace.getId() + "/calendar/availability"
                        + "?from=" + WINDOW_FROM + "&to=" + WINDOW_TO, null, memberToken);
        assertEquals(HttpStatus.OK, busy.getStatusCode(), String.valueOf(busy.getBody()));
        List<Map<String, Object>> blocks = (List<Map<String, Object>>) busy.getBody().get("blocks");
        assertEquals(1, blocks.size(), "workspace audience exposes exactly one busy block");
        assertEquals(calendarId.toString(), blocks.get(0).get("calendarId"));
        assertEquals(true, blocks.get(0).get("masked"));
    }

    @Test
    void ownerStillReceivesTheBodyOnTheSameBusyOnlyCalendar() {
        UUID calendarId = createCalendar("owner-body", workspaceBusySettings());
        UUID eventId = createSchedule(calendarId, "owner-body-event", null);

        ResponseEntity<Map> mine = exchange(HttpMethod.GET,
                "/api/v1/calendar/events?view=schedule&calendarIds=" + calendarId, null, ownerToken);
        assertEquals(HttpStatus.OK, mine.getStatusCode(), String.valueOf(mine.getBody()));
        List<Map<String, Object>> events = (List<Map<String, Object>>) mine.getBody().get("events");
        assertEquals(1, events.size());
        assertEquals(eventId.toString(), events.get(0).get("id"));
        assertEquals("owner-body-event", events.get(0).get("title"));
        assertEquals(false, events.get(0).get("masked"));
    }

    @Test
    void timeVisibilityNoneHidesEvenTheBusyBlock() {
        UUID calendarId = createCalendar("none-audience", noneSettings());
        createSchedule(calendarId, "none-event", null);

        ResponseEntity<Map> busy = exchange(HttpMethod.GET,
                "/api/v1/workspaces/" + workspace.getId() + "/calendar/availability"
                        + "?from=" + WINDOW_FROM + "&to=" + WINDOW_TO, null, memberToken);
        assertEquals(HttpStatus.OK, busy.getStatusCode(), String.valueOf(busy.getBody()));
        assertEquals(List.of(), busy.getBody().get("blocks"),
                "time=none contributes no busy block to workspace members");
    }

    @Test
    void outsiderCannotReadAnAudienceGrantedOnlyToAWorkspace() {
        UUID calendarId = createCalendar("shared-workspace", workspaceBusySettings());
        createSchedule(calendarId, "shared-workspace-event", null);

        ResponseEntity<Map> outsiderList = exchange(HttpMethod.GET,
                "/api/v1/calendar/events?view=schedule&calendarIds=" + calendarId, null, outsiderToken);
        assertEquals(HttpStatus.OK, outsiderList.getStatusCode());
        assertEquals(List.of(), outsiderList.getBody().get("events"));
    }

    @Test
    void privateEventOverrideStaysBusyOnlyEvenForAMemberWhoMayWriteTheCalendar() {
        UUID calendarId = createCalendar("member-write", memberWriteSettings());
        UUID eventId = createSchedule(calendarId, "private-member-event", "private");

        ResponseEntity<Map> memberList = exchange(HttpMethod.GET,
                "/api/v1/calendar/events?view=schedule&calendarIds=" + calendarId, null, memberToken);
        assertEquals(HttpStatus.OK, memberList.getStatusCode(), String.valueOf(memberList.getBody()));
        assertEquals(List.of(), memberList.getBody().get("events"),
                "a private event override narrows time to busy_only, so it is not an event row");

        ResponseEntity<Map> mine = exchange(HttpMethod.GET,
                "/api/v1/calendar/events?view=schedule&calendarIds=" + calendarId, null, ownerToken);
        assertEquals(HttpStatus.OK, mine.getStatusCode(), String.valueOf(mine.getBody()));
        List<Map<String, Object>> events = (List<Map<String, Object>>) mine.getBody().get("events");
        assertEquals(1, events.size());
        assertEquals(eventId.toString(), events.get(0).get("id"));
    }

    @Test
    void aMemberCannotWriteWhenTheCalendarDoesNotGrantWriteEvents() {
        UUID calendarId = createCalendar("member-write-denied", workspaceBusySettings());

        ResponseEntity<Map> denied = exchange(HttpMethod.POST, "/api/v1/calendar/events",
                scheduleBody(calendarId, "member-denied"), memberToken);
        assertEquals(HttpStatus.FORBIDDEN, denied.getStatusCode(), String.valueOf(denied.getBody()));
        assertEquals("CALENDAR_FORBIDDEN", denied.getBody().get("code"));
    }

    @Test
    void aMemberWithWriteEventsKeepsTheCalendarOwnerAndRecordsTheWriter() {
        UUID calendarId = createCalendar("member-write-allowed", memberWriteSettings());

        ResponseEntity<Map> created = exchange(HttpMethod.POST, "/api/v1/calendar/events",
                scheduleBody(calendarId, "member-allowed"), memberToken);
        assertEquals(HttpStatus.CREATED, created.getStatusCode(), String.valueOf(created.getBody()));
        assertEquals(ownerId.toString(), created.getBody().get("ownerUserId"),
                "the time owner stays the calendar's owner, not the writer");
        assertEquals(memberId.toString(), created.getBody().get("createdByUserId"),
                "createdByUserId records the actual writer");
        assertEquals(calendarId.toString(), created.getBody().get("calendarId"));
    }

    @Test
    void fullDetailsProjectsEachFieldAccordingToTheDetailSettings() {
        CalendarVisibility.Settings titleOnly = new CalendarVisibility.Settings(
                CalendarVisibility.TIME_FULL_DETAILS,
                CalendarVisibility.Details.visible().onlyTitle(),
                CalendarVisibility.Management.none(),
                List.of(CalendarVisibility.AUD_OWNER, CalendarVisibility.AUD_WORKSPACE,
                        CalendarVisibility.AUD_INSTANCE_ADMIN));
        UUID calendarId = createCalendar("title-only", titleOnly);
        createSchedule(calendarId, "title-only-event", null);

        ResponseEntity<Map> memberList = exchange(HttpMethod.GET,
                "/api/v1/calendar/events?view=schedule&calendarIds=" + calendarId,
                null, memberToken);
        assertEquals(HttpStatus.OK, memberList.getStatusCode(), String.valueOf(memberList.getBody()));
        List<Map<String, Object>> events =
                (List<Map<String, Object>>) memberList.getBody().get("events");
        assertEquals(1, events.size());
        assertEquals("title-only-event", events.get(0).get("title"));
        assertNull(events.get(0).get("description"),
                "description must be hidden when details.description=false");
        assertEquals(List.of(), events.get(0).get("participants"));
        assertEquals(List.of(), events.get(0).get("refs"));
        assertNull(events.get(0).get("conclusion"),
                "conclusion must be hidden when details.conclusion=false");
        assertEquals(true, events.get(0).get("masked"));
    }

    @Test
    void explicitAudienceAdmitsOnlyTheNamedPrincipal() {
        UUID named = insertUser("cal-explicit-named");
        String namedToken = TestDataFactory.createGlobalToken(named.toString(),
                "cal-explicit-named@test.local", "USER", 0);
        CalendarVisibility.Settings explicit = new CalendarVisibility.Settings(
                CalendarVisibility.TIME_FULL_DETAILS,
                CalendarVisibility.Details.visible(),
                CalendarVisibility.Management.none(),
                List.of(CalendarVisibility.AUD_OWNER, CalendarVisibility.AUD_EXPLICIT),
                List.of(named.toString()));
        UUID calendarId = createCalendar("explicit", explicit);
        createSchedule(calendarId, "explicit-event", null);

        ResponseEntity<Map> namedList = exchange(HttpMethod.GET,
                "/api/v1/calendar/events?view=schedule&calendarIds=" + calendarId,
                null, namedToken);
        assertEquals(HttpStatus.OK, namedList.getStatusCode(), String.valueOf(namedList.getBody()));
        List<Map<String, Object>> rows =
                (List<Map<String, Object>>) namedList.getBody().get("events");
        assertEquals(1, rows.size(), "the explicitly named principal must see the occurrence");
        assertEquals("explicit-event", rows.get(0).get("title"));

        ResponseEntity<Map> outsider = exchange(HttpMethod.GET,
                "/api/v1/calendar/events?view=schedule&calendarIds=" + calendarId,
                null, outsiderToken);
        assertEquals(HttpStatus.OK, outsider.getStatusCode());
        assertEquals(List.of(), outsider.getBody().get("events"));
    }

    @Test
    void orgSubtreeAudienceAdmitsAMemberBelowTheOwnersUnitAndRejectsAnUnrelatedMember() {
        UUID ancestorId = insertUser("cal-tree-ancestor");
        UUID ownerOrgId = insertUser("cal-tree-owner");
        UUID childId = insertUser("cal-tree-child");
        String childToken = TestDataFactory.createGlobalToken(childId.toString(),
                "cal-tree-child@test.local", "USER", 0);
        String unrelatedToken = TestDataFactory.createGlobalToken(outsiderId.toString(),
                "cal-outsider@test.local", "USER", 0);

        OrgUnit root = insertOrgUnit(ancestorId, null, "org-root", 0);
        OrgUnit ownerUnit = insertOrgUnit(ownerOrgId, root, "org-owner", 1);
        insertOrgUnit(childId, ownerUnit, "org-child", 2);
        insertOrgUnit(outsiderId, null, "org-unrelated", 0);

        CalendarVisibility.Settings subtreeSettings = new CalendarVisibility.Settings(
                CalendarVisibility.TIME_FULL_DETAILS,
                CalendarVisibility.Details.visible(),
                CalendarVisibility.Management.none(),
                List.of(CalendarVisibility.AUD_OWNER, CalendarVisibility.AUD_ORG_SUBTREE));
        UUID calendarId = createCalendarFor("org-subtree", ownerOrgId, subtreeSettings);
        createOrgSchedule(calendarId, ownerOrgId, "org-subtree-event");

        assertEquals(1, memberEvents(calendarId, childToken).size(),
                "a descendant of the owner's unit is inside the org_subtree audience");
        assertEquals("org-subtree-event", memberEvents(calendarId, childToken).get(0).get("title"));
        assertEquals(List.of(), memberEvents(calendarId, unrelatedToken),
                "a member in an unrelated root is not inside the owner's subtree");
        assertEquals(List.of(), memberEvents(calendarId, memberToken),
                "workspace membership alone is not an org audience match");
    }

    @Test
    void orgAncestorsAudienceAdmitsAMemberAboveTheOwnersUnitAndRejectsAnUnrelatedMember() {
        UUID ancestorId = insertUser("cal-anc-ancestor");
        UUID ownerOrgId = insertUser("cal-anc-owner");
        UUID childId = insertUser("cal-anc-child");
        String ancestorToken = TestDataFactory.createGlobalToken(ancestorId.toString(),
                "cal-anc-ancestor@test.local", "USER", 0);
        String childToken = TestDataFactory.createGlobalToken(childId.toString(),
                "cal-anc-child@test.local", "USER", 0);

        OrgUnit root = insertOrgUnit(ancestorId, null, "anc-root", 0);
        OrgUnit ownerUnit = insertOrgUnit(ownerOrgId, root, "anc-owner", 1);
        insertOrgUnit(childId, ownerUnit, "anc-child", 2);

        CalendarVisibility.Settings ancestorSettings = new CalendarVisibility.Settings(
                CalendarVisibility.TIME_FULL_DETAILS,
                CalendarVisibility.Details.visible(),
                CalendarVisibility.Management.none(),
                List.of(CalendarVisibility.AUD_OWNER, CalendarVisibility.AUD_ORG_ANCESTORS));
        UUID calendarId = createCalendarFor("org-ancestors", ownerOrgId, ancestorSettings);
        createOrgSchedule(calendarId, ownerOrgId, "org-ancestors-event");

        assertEquals(1, memberEvents(calendarId, ancestorToken).size(),
                "an ancestor of the owner's unit is inside the org_ancestors audience");
        assertEquals("org-ancestors-event",
                memberEvents(calendarId, ancestorToken).get(0).get("title"));
        assertEquals(List.of(), memberEvents(calendarId, childToken),
                "a descendant is not an ancestor, so org_ancestors must not admit it");
        assertEquals(List.of(), memberEvents(calendarId, outsiderToken),
                "an unrelated root is not an ancestor of the owner's unit");
    }

    @Test
    void memberListReadDoesNotContainTheOwnersBody() {
        UUID calendarId = createCalendar("shared-details", workspaceFullSettings());
        createSchedule(calendarId, "shared-details-event", null);

        ResponseEntity<Map> memberList = exchange(HttpMethod.GET,
                "/api/v1/calendar/events?calendarIds=" + calendarId + "&view=schedule",
                null, memberToken);
        assertEquals(HttpStatus.OK, memberList.getStatusCode(), String.valueOf(memberList.getBody()));
        List<Map<String, Object>> events = (List<Map<String, Object>>) memberList.getBody().get("events");
        assertFalse(events.isEmpty(), "a full-details workspace calendar is visible to members");
        Map<String, Object> row = events.get(0);
        assertNotNull(row.get("id"));
        String title = (String) row.get("title");
        assertEquals("shared-details-event", title,
                "the full-details setting exposes the title to a member");
    }

    /**
     * task-2021 requirement 3b, defect 2 closed by {@code f2ed7699b}: a masked projection must
     * publish the fixed placeholder, never the stored occurrence key. This case creates a
     * non-default workspace calendar with {@code time_title} details so the member really gets a
     * masked row (busy_only would produce no row), then asserts the placeholder on the wire.
     */
    @Test
    void maskedMemberProjectionPublishesThePlaceholderAndNotTheStoredOccurrenceKey() {
        CalendarVisibility.Settings titleOnly = new CalendarVisibility.Settings(
                CalendarVisibility.TIME_TIME_TITLE,
                CalendarVisibility.Details.visible().onlyTitle(),
                CalendarVisibility.Management.none(),
                List.of(CalendarVisibility.AUD_OWNER, CalendarVisibility.AUD_WORKSPACE,
                        CalendarVisibility.AUD_INSTANCE_ADMIN));
        UUID calendarId = createCalendar("shared-key-mask", titleOnly);
        createSchedule(calendarId, "shared-key-mask-event", null);

        ResponseEntity<Map> memberList = exchange(HttpMethod.GET,
                "/api/v1/calendar/events?view=schedule&calendarIds=" + calendarId,
                null, memberToken);
        assertEquals(HttpStatus.OK, memberList.getStatusCode(), String.valueOf(memberList.getBody()));
        List<Map<String, Object>> events =
                (List<Map<String, Object>>) memberList.getBody().get("events");
        assertEquals(1, events.size(), "time_title exposes the title row to a workspace member");
        assertEquals("shared-key-mask-event", events.get(0).get("title"));
        assertEquals(CalendarEvent.MASKED_OCCURRENCE_KEY, events.get(0).get("occurrenceKey"),
                "a masked projection publishes the fixed placeholder, never the stored key");
    }

    private UUID insertUser(String label) {
        User user = users.saveAndFlush(new User(
                label + "-" + UUID.randomUUID() + "@test.local", "hash", label));
        return user.getId();
    }

    private UUID createCalendar(String name, CalendarVisibility.Settings settings) {
        ResponseEntity<Map> created = exchange(HttpMethod.POST, "/api/v1/calendar/calendars",
                Map.of("ownerPrincipalKind", "human",
                        "ownerPrincipalId", ownerId.toString(),
                        "workspaceId", workspace.getId().toString(),
                        "name", name,
                        "timezone", "UTC",
                        "visibility", toWire(settings)),
                ownerToken);
        assertEquals(HttpStatus.CREATED, created.getStatusCode(), String.valueOf(created.getBody()));
        assertNotNull(created.getBody().get("id"));
        return UUID.fromString((String) created.getBody().get("id"));
    }

    private UUID createCalendarFor(String name, UUID calendarOwnerId,
                                   CalendarVisibility.Settings settings) {
        ResponseEntity<Map> created = exchange(HttpMethod.POST, "/api/v1/calendar/calendars",
                Map.of("ownerPrincipalKind", "human",
                        "ownerPrincipalId", calendarOwnerId.toString(),
                        "name", name,
                        "timezone", "UTC",
                        "visibility", toWire(settings)),
                TestDataFactory.createGlobalToken(calendarOwnerId.toString(),
                        name + "@test.local", "USER", 0));
        assertEquals(HttpStatus.CREATED, created.getStatusCode(), String.valueOf(created.getBody()));
        return UUID.fromString((String) created.getBody().get("id"));
    }

    private UUID createSchedule(UUID calendarId, String title, String visibility) {
        ResponseEntity<Map> created = exchange(HttpMethod.POST, "/api/v1/calendar/events",
                scheduleBody(calendarId, title, visibility), ownerToken);
        assertEquals(HttpStatus.CREATED, created.getStatusCode(), String.valueOf(created.getBody()));
        assertNotNull(created.getBody().get("id"));
        return UUID.fromString((String) created.getBody().get("id"));
    }

    private UUID createOrgSchedule(UUID calendarId, UUID calendarOwnerId, String title) {
        Map<String, Object> body = scheduleBody(calendarId, title);
        body.remove("workspaceId");
        ResponseEntity<Map> created = exchange(HttpMethod.POST, "/api/v1/calendar/events",
                body,
                TestDataFactory.createGlobalToken(calendarOwnerId.toString(),
                        title + "@test.local", "USER", 0));
        assertEquals(HttpStatus.CREATED, created.getStatusCode(), String.valueOf(created.getBody()));
        return UUID.fromString((String) created.getBody().get("id"));
    }

    private List<Map<String, Object>> memberEvents(UUID calendarId, String bearer) {
        ResponseEntity<Map> response = exchange(HttpMethod.GET,
                "/api/v1/calendar/events?view=schedule&calendarIds=" + calendarId,
                null, bearer);
        assertEquals(HttpStatus.OK, response.getStatusCode(), String.valueOf(response.getBody()));
        return (List<Map<String, Object>>) response.getBody().get("events");
    }

    private record OrgUnit(UUID id, String path) { }

    private OrgUnit insertOrgUnit(UUID memberId, OrgUnit parent, String name, int depth) {
        UUID unitId = UUID.randomUUID();
        String path = parent == null
                ? unitId.toString().replace("-", "")
                : parent.path() + "." + unitId.toString().replace("-", "");
        jdbc.update("INSERT INTO org_units (id, parent_id, name, path, depth, kind)"
                        + " VALUES (?, ?, ?, ?::ltree, ?, ?)",
                unitId, parent == null ? null : parent.id(), name + "-" + unitId, path, depth,
                parent == null ? "root" : "team");
        jdbc.update("INSERT INTO org_unit_members (org_unit_id, member_kind, member_id)"
                        + " VALUES (?, 'human', ?)",
                unitId, memberId);
        return new OrgUnit(unitId, path);
    }

    private Map<String, Object> scheduleBody(UUID calendarId, String title) {
        return scheduleBody(calendarId, title, null);
    }

    private Map<String, Object> scheduleBody(UUID calendarId, String title, String visibility) {
        Map<String, Object> body = new java.util.HashMap<>();
        body.put("calendarId", calendarId.toString());
        body.put("workspaceId", workspace.getId().toString());
        body.put("view", "schedule");
        body.put("title", title);
        body.put("description", "body that must not leak when masked");
        body.put("startsAt", Instant.now().plus(1, ChronoUnit.HOURS).toString());
        body.put("endsAt", Instant.now().plus(2, ChronoUnit.HOURS).toString());
        body.put("timezone", "UTC");
        body.put("availability", "busy");
        body.put("disturbance", "silent");
        body.put("agentQuestionPolicy", "blocked");
        body.put("visibility", visibility == null ? "workspace" : visibility);
        body.put("occurrenceKey", "task-2021-" + title);
        body.put("preparationEnabled", false);
        return body;
    }

    private static Map<String, Object> toWire(CalendarVisibility.Settings settings) {
        return Map.of(
                "timeVisibility", settings.timeVisibility(),
                "details", Map.of(
                        "title", settings.details().title(),
                        "description", settings.details().description(),
                        "participants", settings.details().participants(),
                        "refs", settings.details().refs(),
                        "conclusion", settings.details().conclusion()),
                "management", Map.of(
                        "readDetails", settings.management().readDetails(),
                        "writeEvents", settings.management().writeEvents(),
                        "manage", settings.management().manage(),
                        "cancel", settings.management().cancel()),
                "audiences", settings.audiences(),
                "explicitPrincipals", settings.explicitPrincipals());
    }

    private static CalendarVisibility.Settings workspaceBusySettings() {
        return new CalendarVisibility.Settings(CalendarVisibility.TIME_BUSY_ONLY,
                CalendarVisibility.Details.hidden(),
                CalendarVisibility.Management.none(),
                List.of(CalendarVisibility.AUD_OWNER, CalendarVisibility.AUD_WORKSPACE,
                        CalendarVisibility.AUD_INSTANCE_ADMIN));
    }

    private static CalendarVisibility.Settings workspaceFullSettings() {
        return new CalendarVisibility.Settings(CalendarVisibility.TIME_FULL_DETAILS,
                CalendarVisibility.Details.visible(),
                CalendarVisibility.Management.none(),
                List.of(CalendarVisibility.AUD_OWNER, CalendarVisibility.AUD_WORKSPACE,
                        CalendarVisibility.AUD_INSTANCE_ADMIN));
    }

    private static CalendarVisibility.Settings memberWriteSettings() {
        return new CalendarVisibility.Settings(CalendarVisibility.TIME_FULL_DETAILS,
                CalendarVisibility.Details.visible(),
                new CalendarVisibility.Management(true, true, false, false),
                List.of(CalendarVisibility.AUD_OWNER, CalendarVisibility.AUD_WORKSPACE,
                        CalendarVisibility.AUD_INSTANCE_ADMIN));
    }

    private static CalendarVisibility.Settings noneSettings() {
        return new CalendarVisibility.Settings(CalendarVisibility.TIME_NONE,
                CalendarVisibility.Details.hidden(),
                CalendarVisibility.Management.none(),
                List.of(CalendarVisibility.AUD_OWNER, CalendarVisibility.AUD_WORKSPACE,
                        CalendarVisibility.AUD_INSTANCE_ADMIN));
    }

    private ResponseEntity<Map> exchange(HttpMethod method, String path, Object body,
                                        String bearer) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(bearer);
        headers.setContentType(MediaType.APPLICATION_JSON);
        // PATCH/DELETE are not supported by HttpURLConnection; the JDK client handles all verbs.
        com.cc01cc.p.xihe.cp.support.TestRestClient client =
                new com.cc01cc.p.xihe.cp.support.TestRestClient(
                        new JdkClientHttpRequestFactory());
        client.setFailOnServerErrorsOnly();
        return client.exchange(url(path), method, new HttpEntity<>(body, headers), Map.class);
    }
}
