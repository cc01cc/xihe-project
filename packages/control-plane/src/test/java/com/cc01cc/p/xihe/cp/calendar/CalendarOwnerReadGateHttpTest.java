package com.cc01cc.p.xihe.cp.calendar;

import com.cc01cc.p.xihe.cp.AbstractReusableIntegrationTest;
import com.cc01cc.p.xihe.cp.agent.AgentUserDataConsentService;
import com.cc01cc.p.xihe.cp.principal.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.workspace.entity.Workspace;
import com.cc01cc.p.xihe.cp.integration.TestDataFactory;
import com.cc01cc.p.xihe.cp.integration.WorkspaceFixture;
import com.cc01cc.p.xihe.cp.principal.repository.AgentPrincipalRepository;
import com.cc01cc.p.xihe.cp.auth.repository.UserRepository;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceRepository;
import com.cc01cc.p.xihe.cp.support.TestAgentPrincipals;
import com.cc01cc.p.xihe.cp.support.TestWorkspaceCleanup;
import org.junit.jupiter.api.AfterEach;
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
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * task-2001: calendar owner reads distinguish range metadata from one-event body disclosure.
 */
class CalendarOwnerReadGateHttpTest extends AbstractReusableIntegrationTest {

    private static final Instant FROM = Instant.now().minus(1, ChronoUnit.DAYS);
    private static final Instant TO = Instant.now().plus(2, ChronoUnit.DAYS);

    @Autowired private UserRepository users;
    @Autowired private AgentPrincipalRepository principals;
    @Autowired private WorkspaceRepository workspaces;
    @Autowired private WorkspaceFixture workspaceFixture;
    @Autowired private CalendarEventRepository events;
    @Autowired private CalendarRepository calendars;
    @Autowired private AgentUserDataConsentService consentService;
    @Autowired private JdbcTemplate jdbc;

    private UUID ownerId;
    private UUID targetA;
    private UUID targetB;
    private UUID agentId;
    private UUID workspaceId;
    private UUID calendarId;
    private String ownerToken;

    @BeforeEach
    void fixture() {
        ownerId = insertUser("calendar-read-owner");
        targetA = insertUser("calendar-read-a");
        targetB = insertUser("calendar-read-b");
        Workspace workspace = workspaceFixture.createOwnedWorkspace(
                "calendar-read-workspace", ownerId.toString());
        workspaceId = workspace.getId();

        AgentPrincipal agent = TestAgentPrincipals.newUserAgentPrincipal(ownerId);
        agent.setName("calendar-read-agent-" + UUID.randomUUID().toString().substring(0, 8));
        agent.setCreatedByUserId(ownerId.toString());
        agent.setDataPartition(AgentPrincipal.DATA_PARTITION_ACTING_USER);
        agent.setContentVisibilityPolicy(
                AgentPrincipal.CONTENT_VISIBILITY_OWNER_CONTENT_WITH_CONSENT);
        agentId = principals.saveAndFlush(agent).getId();
        ownerToken = TestDataFactory.createWorkspaceToken(ownerId.toString(),
                "calendar-read@test.local", "USER", workspaceId.toString(), 0);
        calendarId = createAgentCalendar();
    }

    @AfterEach
    void clean() {
        if (calendarId != null) {
            jdbc.update("DELETE FROM human_notifications WHERE security_resource_type = 'calendar_event'"
                    + " AND security_resource_id IN (SELECT CAST(id AS VARCHAR) FROM calendar_events"
                    + " WHERE calendar_id = CAST(? AS UUID))", calendarId.toString());
            jdbc.update("DELETE FROM agent_user_data_consents WHERE agent_principal_id = CAST(? AS UUID)",
                    agentId.toString());
            jdbc.update("DELETE FROM calendar_events WHERE calendar_id = CAST(? AS UUID)",
                    calendarId.toString());
            calendars.deleteById(calendarId);
        }
        if (agentId != null) {
            principals.deleteById(agentId);
        }
        jdbc.update("DELETE FROM audit_logs WHERE user_id = CAST(? AS UUID)", ownerId.toString());
        if (workspaceId != null) {
            TestWorkspaceCleanup.deleteWorkspace(jdbc, workspaceId);
        }
        if (targetA != null) {
            users.deleteById(targetA);
        }
        if (targetB != null) {
            users.deleteById(targetB);
        }
        users.deleteById(ownerId);
    }

    @Test
    void singleEventWithConsentReturnsBodyOnceWithAuditAndNotice() {
        CalendarEvent event = event(targetA, "A private plan", "private body");
        consent(targetA, event.getId());

        ResponseEntity<Map> response = get("/api/v1/calendar/events/" + event.getId());

        assertEquals(HttpStatus.OK, response.getStatusCode(), String.valueOf(response.getBody()));
        assertEquals("A private plan", response.getBody().get("title"));
        assertEquals("private body", response.getBody().get("description"));
        assertEquals(false, response.getBody().get("masked"));
        assertEquals(1, ownerReadAudits());
        assertEquals(1, ownerNotices(targetA, event.getId()));
    }

    @Test
    void singleEventWithoutConsentReturnsMaskedMetadataAndNoEvidence() {
        CalendarEvent event = event(targetA, "masked title", "masked body");

        ResponseEntity<Map> response = get("/api/v1/calendar/events/" + event.getId());

        assertEquals(HttpStatus.OK, response.getStatusCode(), String.valueOf(response.getBody()));
        assertEquals(true, response.getBody().get("masked"));
        assertEquals("owner_content_with_consent", response.getBody().get("maskedReason"));
        assertFalse(response.getBody().toString().contains("masked body"));
        assertEquals(0, ownerReadAudits());
        assertEquals(0, ownerNotices(targetA, event.getId()));
    }

    @Test
    void consentForATargetCannotReadBTargetOrAnotherEvent() {
        CalendarEvent aOne = event(targetA, "A one", "A one body");
        CalendarEvent aTwo = event(targetA, "A two", "A two body");
        CalendarEvent b = event(targetB, "B secret", "B secret body");
        consent(targetA, aOne.getId());

        ResponseEntity<Map> allowed = get("/api/v1/calendar/events/" + aOne.getId());
        assertEquals(HttpStatus.OK, allowed.getStatusCode());
        assertEquals("A one body", allowed.getBody().get("description"));

        ResponseEntity<Map> otherResource = get("/api/v1/calendar/events/" + aTwo.getId());
        assertEquals(HttpStatus.OK, otherResource.getStatusCode());
        assertEquals(true, otherResource.getBody().get("masked"));
        assertFalse(otherResource.getBody().toString().contains("A two body"));

        ResponseEntity<Map> otherUser = get("/api/v1/calendar/events/" + b.getId());
        assertEquals(HttpStatus.OK, otherUser.getStatusCode());
        assertEquals(true, otherUser.getBody().get("masked"));
        assertFalse(otherUser.getBody().toString().contains("B secret body"));
        assertEquals(1, ownerReadAudits());
        assertEquals(1, ownerNotices(targetA, aOne.getId()));
        assertEquals(0, ownerNotices(targetB, b.getId()));
    }

    @Test
    void rangeReadMasksOtherSubjectsAndWritesNoEvidence() {
        event(targetA, "list title", "list body");

        ResponseEntity<Map> response = get("/api/v1/calendar/events?view=schedule&calendarIds="
                + calendarId + "&from=" + FROM + "&to=" + TO);

        assertEquals(HttpStatus.OK, response.getStatusCode(), String.valueOf(response.getBody()));
        List<Map<String, Object>> rows =
                (List<Map<String, Object>>) response.getBody().get("events");
        assertEquals(1, rows.size(), String.valueOf(response.getBody()));
        assertEquals(true, rows.getFirst().get("masked"));
        assertFalse(rows.toString().contains("list body"));
        assertEquals(0, ownerReadAudits());
        assertEquals(0, ownerNotices(targetA, UUID.fromString(String.valueOf(
                rows.getFirst().get("id")))));
    }

    private UUID createAgentCalendar() {
        ResponseEntity<Map> created = exchange(HttpMethod.POST, "/api/v1/calendar/calendars",
                Map.of("ownerPrincipalKind", "agent",
                        "ownerPrincipalId", agentId.toString(),
                        "workspaceId", workspaceId.toString(),
                        "name", "agent owner read calendar",
                        "timezone", "UTC",
                        "visibility", Map.of(
                                "timeVisibility", "full_details",
                                "details", Map.of("title", true, "description", true,
                                        "participants", true, "refs", true,
                                        "conclusion", true),
                                "management", Map.of("readDetails", true, "writeEvents", true,
                                        "manage", true, "cancel", true),
                                "audiences", List.of("owner", "instance_admin"),
                                "explicitPrincipals", List.of())));
        assertEquals(HttpStatus.CREATED, created.getStatusCode(), String.valueOf(created.getBody()));
        return UUID.fromString(String.valueOf(created.getBody().get("id")));
    }

    private CalendarEvent event(UUID subject, String title, String description) {
        Instant startsAt = Instant.now().plus(10, ChronoUnit.MINUTES);
        CalendarEvent event = CalendarEvent.create();
        event.setCalendarId(calendarId);
        event.setWorkspaceId(workspaceId);
        event.setOwnerUserId(ownerId);
        event.setSubjectUserId(subject);
        event.setCreatorType(CalendarEvent.CREATOR_AGENT);
        event.setCreatedByAgentPrincipalId(agentId);
        event.setViewKind(CalendarEvent.VIEW_SCHEDULE);
        event.setStatus(CalendarEvent.STATUS_PROPOSED);
        event.setTitle(title);
        event.setDescription(description);
        event.setStartsAt(startsAt);
        event.setEndsAt(startsAt.plus(30, ChronoUnit.MINUTES));
        event.setTimezone("UTC");
        event.setAvailability(CalendarEvent.AVAILABILITY_BUSY);
        event.setDisturbance(CalendarEvent.DISTURBANCE_ASYNC);
        event.setAgentQuestionPolicy(CalendarEvent.AGENT_QUESTIONS_BLOCKED);
        event.setOccurrenceKey("owner-read-" + UUID.randomUUID());
        return events.saveAndFlush(event);
    }

    private void consent(UUID subject, UUID eventId) {
        consentService.grant(subject, agentId, new AgentUserDataConsentService.ConsentRequest(
                "calendar_event", eventId.toString(), Instant.now().plusSeconds(3600)));
    }

    private UUID insertUser(String label) {
        String unique = UUID.randomUUID().toString().substring(0, 8);
        return users.saveAndFlush(new User(label + "-" + unique + "@test.local",
                "hash", label)).getId();
    }

    private ResponseEntity<Map> get(String path) {
        return exchange(HttpMethod.GET, path, null);
    }

    private ResponseEntity<Map> exchange(HttpMethod method, String path, Object body) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(ownerToken);
        headers.setContentType(MediaType.APPLICATION_JSON);
        return restClient.exchange(url(path), method, new HttpEntity<>(body, headers), Map.class);
    }

    private int ownerReadAudits() {
        Integer count = jdbc.queryForObject("""
                SELECT count(*) FROM audit_logs
                WHERE user_id = CAST(? AS UUID) AND action = 'agent_owner_data_access'
                """, Integer.class, ownerId);
        return count == null ? 0 : count;
    }

    private int ownerNotices(UUID recipient, UUID eventId) {
        Integer count = jdbc.queryForObject("""
                SELECT count(*) FROM human_notifications
                WHERE recipient_user_id = CAST(? AS UUID)
                  AND security_resource_type = 'calendar_event'
                  AND security_resource_id = ?
                """, Integer.class, recipient, eventId.toString());
        return count == null ? 0 : count;
    }
}
