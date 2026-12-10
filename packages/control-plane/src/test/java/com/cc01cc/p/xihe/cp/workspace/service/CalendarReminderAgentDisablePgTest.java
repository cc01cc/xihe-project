package com.cc01cc.p.xihe.cp.workspace.service;

import com.cc01cc.p.xihe.cp.AbstractIntegrationTest;
import com.cc01cc.p.xihe.cp.auth.AuthResponse;
import com.cc01cc.p.xihe.cp.auth.RegisterRequest;
import com.cc01cc.p.xihe.cp.calendar.CalendarEvent;
import com.cc01cc.p.xihe.cp.calendar.CalendarEvent.EventInput;
import com.cc01cc.p.xihe.cp.calendar.CalendarEvent.EventView;
import com.cc01cc.p.xihe.cp.calendar.CalendarService;
import com.cc01cc.p.xihe.cp.principal.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.workspace.entity.Workspace;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceAgent;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceRole;
import com.cc01cc.p.xihe.cp.integration.TestDataFactory;
import com.cc01cc.p.xihe.cp.integration.WorkspaceFixture;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceAgentRepository;
import com.cc01cc.p.xihe.cp.scheduled.CalendarReminderKeys;
import com.cc01cc.p.xihe.cp.scheduled.CalendarReminderProjectionService;
import com.cc01cc.p.xihe.cp.scheduled.CalendarReminderRepository;
import com.cc01cc.p.xihe.cp.principal.service.AgentPrincipalService;
import com.cc01cc.p.xihe.cp.principal.service.AgentTemplateService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * task-2022: real PostgreSQL acceptance for Agent disable calendar-reminder cleanup.
 *
 * <p>The calendar rows come from the product proposal path and the reminder rows from the product
 * projection service. Only the one seeded condition the task allows — a reminder occurrence that
 * already fired — is written with the schema's {@code published} shape; the due scanner itself is
 * covered by {@code CalendarReminderIntegrationTest}. Disable goes through the public HTTP route.
 * </p>
 */
@TestPropertySource(properties = {
        "cp.scheduled.scan-initial-delay-ms=3600000",
        "cp.scheduled.scan-interval-ms=3600000",
        "cp.trigger.fanout-initial-delay-ms=3600000",
        "cp.trigger.worker-initial-delay-ms=3600000"
})
class CalendarReminderAgentDisablePgTest extends AbstractIntegrationTest {

    @Autowired private WorkspaceFixture workspaces;
    @Autowired private WorkspaceAgentRepository workspaceAgents;
    @Autowired private AgentTemplateService agentTemplates;
    @Autowired private AgentPrincipalService agentPrincipals;
    @Autowired private CalendarService calendars;
    @Autowired private CalendarReminderProjectionService reminderProjection;
    @Autowired private CalendarReminderRepository reminderConfigs;
    @Autowired private JdbcTemplate jdbc;

    private String ownerToken;
    private UUID ownerId;
    private UUID workspaceId;
    private UUID agentId;

    @AfterEach
    void clearTenant() {
        com.cc01cc.p.xihe.cp.config.TenantContext.clear();
    }

    @Test
    void disableCancelsTwoUnpublishedRemindersAndEnableNeverRevivesThem() {
        fixture("unpublished");
        EventView first = agentProposal("first");
        EventView second = agentProposal("second");
        arm(first);
        arm(second);
        assertEquals(1, reminderConfigs.findByCalendarEventId(first.id()).size());
        assertEquals(1, reminderConfigs.findByCalendarEventId(second.id()).size());

        assertEquals(HttpStatus.NO_CONTENT, lifecycle("disable").getStatusCode());

        assertEquals(0, openOccurrences(first.id()),
                "disable cancels the unpublished occurrence of the first future event");
        assertEquals(0, openOccurrences(second.id()),
                "disable cancels the unpublished occurrence of the second future event");
        assertEquals(2, cancelledCalendarRemindersAudit(),
                "the disable audit records cancelledCalendarReminders=2 without event bodies");
        assertEquals(1, reminderConfigs.findByCalendarEventId(first.id()).size(),
                "cancel stops the projection only; the config row stays");

        assertEquals(HttpStatus.NO_CONTENT, lifecycle("enable").getStatusCode());
        assertEquals(0, openOccurrences(first.id()),
                "enable does not revive the reminder cancelled by disable");
        assertEquals(0, openOccurrences(second.id()),
                "enable does not revive the reminder cancelled by disable");
        assertEquals(1, reminderConfigs.findByCalendarEventId(first.id()).size(),
                "enable never re-creates an old reminder config");
    }

    @Test
    void publishedOccurrenceSurvivesDisableWhileTheEventCancelPathStillStopsIt() {
        fixture("published");
        EventView event = agentProposal("published");
        arm(event);
        seedPublishedOccurrence(config(event.id()));
        UUID scheduledTaskId = config(event.id()).scheduledTaskId();
        assertEquals("published", occurrenceStatus(scheduledTaskId),
                "fixture precondition: the reminder occurrence already fired");

        assertEquals(HttpStatus.NO_CONTENT, lifecycle("disable").getStatusCode());
        assertEquals("published", occurrenceStatus(scheduledTaskId),
                "disable must not rewrite an occurrence that already notified a human");

        // LEAD ruling A evidence: the event-cancel path still stops the same published occurrence,
        // because the business event itself no longer exists.
        reminderProjection.cancel(event.id(), "calendar_event_cancelled");
        assertEquals("cancelled", occurrenceStatus(scheduledTaskId),
                "the event-cancel path still cancels the published occurrence (semantics split)");
    }

    @Test
    void cancelUnpublishedLeavesThePublishedOccurrenceUntouchedOnTheSameConfig() {
        fixture("compare");
        EventView event = agentProposal("compare");
        arm(event);
        seedPublishedOccurrence(config(event.id()));
        UUID scheduledTaskId = config(event.id()).scheduledTaskId();

        reminderProjection.cancelUnpublished(event.id(), "agent_disabled");
        assertEquals("published", occurrenceStatus(scheduledTaskId),
                "cancelUnpublished never rewrites a published occurrence");

        reminderProjection.cancel(event.id(), "calendar_event_cancelled");
        assertEquals("cancelled", occurrenceStatus(scheduledTaskId),
                "cancel still rewrites the same published occurrence");
    }

    @Test
    void reArmWhileDisabledIsRejectedByTheAvailabilityGuard() {
        fixture("rearm");
        EventView event = agentProposal("rearm");
        int configsBefore = reminderConfigs.findByCalendarEventId(event.id()).size();
        assertEquals(HttpStatus.NO_CONTENT, lifecycle("disable").getStatusCode());

        reminderProjection.arm(event.id(), CalendarReminderKeys.DEFAULT_OFFSET_SEC);

        assertEquals(0, openOccurrences(event.id()),
                "re-arm by a disabled creator Agent creates no live occurrence");
        assertEquals(configsBefore, reminderConfigs.findByCalendarEventId(event.id()).size(),
                "a rejected re-arm writes no second reminder config");
    }

    private void fixture(String label) {
        String unique = UUID.randomUUID().toString().substring(0, 8);
        ResponseEntity<AuthResponse> registered = restClient.postForEntity(
                url("/api/v1/auth/register"),
                new RegisterRequest("calendar-disable-" + label + "-" + unique + "@test.com",
                        TestDataFactory.PASSWORD, "Calendar " + label, "cd" + unique),
                AuthResponse.class);
        assertEquals(HttpStatus.CREATED, registered.getStatusCode());
        ownerToken = registered.getBody().getAccessToken();
        ownerId = UUID.fromString(registered.getBody().getUser().getId());
        Workspace workspace = workspaces.createOwnedWorkspace(
                "task-2022 " + label, ownerId.toString());
        workspaceId = workspace.getId();
        workspaces.bindWorkspaceRole(workspaceId.toString(), ownerId.toString(), WorkspaceRole.OWNER);
        var template = agentTemplates.resolveForCreation(ownerId.toString(),
                workspaceId.toString(), null).snapshot();
        AgentPrincipal agent = agentPrincipals.createPrincipal(ownerId.toString(),
                "CalendarAgent" + label + unique, null, template);
        agentId = agent.getId();
        workspaceAgents.saveAndFlush(new WorkspaceAgent(agentId.toString(), workspaceId.toString(),
                agent.getTemplateSnapshot().get("permissions").deepCopy()));
    }

    /** Agent proposal → human accept, both through the product service. Accept arms the reminder. */
    private EventView agentProposal(String key) {
        Instant startsAt = Instant.now().plusSeconds(3600).truncatedTo(ChronoUnit.MICROS);
        EventView proposed = calendars.proposeForAgent(agentId, ownerId, workspaceId,
                new EventInput("schedule", "task-2022 " + key, "reminder disable acceptance",
                        startsAt, startsAt.plusSeconds(1800), "UTC", "busy", "async", "blocked",
                        "workspace", null, null, null, List.of(), List.of(), null, false,
                        null, null));
        return calendars.respond(ownerId.toString(), proposed.id(), proposed.revision(),
                CalendarEvent.STATUS_ACCEPTED);
    }

    private void arm(EventView event) {
        reminderProjection.arm(event.id(), CalendarReminderKeys.DEFAULT_OFFSET_SEC);
    }

    private CalendarReminderRepository.ReminderConfig config(UUID eventId) {
        return reminderConfigs.findByCalendarEventId(eventId).stream().findFirst().orElseThrow();
    }

    /**
     * The one seeded condition task-2022 allows: an already-published reminder occurrence. The
     * row is written in the schema's published shape because the event fact is immutable and
     * cannot be regenerated after the fact; the scanner that normally writes it is covered by
     * {@code CalendarReminderIntegrationTest}.
     */
    private void seedPublishedOccurrence(CalendarReminderRepository.ReminderConfig config) {
        Instant scheduledFor = Instant.now().minusSeconds(60).truncatedTo(ChronoUnit.MICROS);
        UUID triggerEventId = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO trigger_events (id, event_key, type, workspace_id, source_kind,
                    source_id, actor_kind, actor_id, subject_type, subject_id, visibility,
                    occurred_at, payload)
                VALUES (?, ?, 'calendar.event.starting_soon', ?, 'calendar', ?, 'agent', ?,
                    'calendar_event', ?, 'workspace', NOW(), '{}'::jsonb)
                """, triggerEventId, "task-2022-published:" + triggerEventId, workspaceId,
                config.calendarEventId().toString(), agentId.toString(),
                config.calendarEventId().toString());
        jdbc.update("""
                INSERT INTO trigger_schedule_occurrences (id, schedule_id, occurrence_key,
                    scheduled_for, status, event_id, claimed_at)
                VALUES (?, ?, ?, ?, 'published', ?, NOW())
                """, UUID.randomUUID(), config.scheduledTaskId(),
                config.id() + ":" + scheduledFor, java.sql.Timestamp.from(scheduledFor),
                triggerEventId);
    }

    private int openOccurrences(UUID eventId) {
        int open = 0;
        for (CalendarReminderRepository.ReminderConfig config
                : reminderConfigs.findByCalendarEventId(eventId)) {
            Integer claimed = jdbc.queryForObject("""
                    SELECT COUNT(*) FROM trigger_schedule_occurrences
                    WHERE schedule_id = ? AND status IN ('claimed', 'published')
                    """, Integer.class, config.scheduledTaskId());
            open += claimed == null ? 0 : claimed;
        }
        return open;
    }

    private String occurrenceStatus(UUID scheduledTaskId) {
        return jdbc.queryForObject("""
                SELECT status FROM trigger_schedule_occurrences WHERE schedule_id = ?
                """, String.class, scheduledTaskId);
    }

    private int cancelledCalendarRemindersAudit() {
        Integer value = jdbc.queryForObject("""
                SELECT NULLIF(details::jsonb ->> 'cancelledCalendarReminders', '')::int
                FROM audit_logs
                WHERE action = 'agent_principal_disabled'
                  AND resource_id = ?
                ORDER BY created_at DESC
                LIMIT 1
                """, Integer.class, agentId.toString());
        assertNotNull(value, "disable must write cancelledCalendarReminders");
        return value;
    }

    private ResponseEntity<Map> lifecycle(String action) {
        return restClient.exchange(
                url("/api/v1/agent-principals/" + agentId + "/" + action), HttpMethod.POST,
                new HttpEntity<>(null, headers(ownerToken)), Map.class);
    }

    private HttpHeaders headers(String token) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(token);
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("X-Workspace-Id", workspaceId.toString());
        return headers;
    }
}
