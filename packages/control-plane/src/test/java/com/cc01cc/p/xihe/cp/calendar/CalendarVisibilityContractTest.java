package com.cc01cc.p.xihe.cp.calendar;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.policy.AuthzContext;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * task-1856: the visibility matrix is split into time visibility, detail fields, and management.
 *
 * <p>These are contract tests for the CP resolver: an event override may only narrow; an
 * instance administrator gets details only through an explicit break-glass reason; disabled
 * Agents fail closed because their owner and proposals resolve through agent_owner_user_id.</p>
 */
class CalendarVisibilityContractTest {

    private static final UUID OWNER = UUID.fromString("11111111-1111-4111-8111-111111111111");
    private static final UUID AGENT_OWNER =
            UUID.fromString("22222222-2222-4222-8222-222222222222");
    private static final UUID AGENT =
            UUID.fromString("33333333-3333-4333-8333-333333333333");
    private static final UUID MEMBER =
            UUID.fromString("44444444-4444-4444-8444-444444444444");
    private static final UUID ADMIN = UUID.fromString("55555555-5555-4555-8555-555555555555");
    private static final UUID WORKSPACE =
            UUID.fromString("66666666-6666-4666-8666-666666666666");

    @Test
    void privateCalendarDoesNotLeakBusyToWorkspaceMembers() {
        CalendarAgentLookup agents = Mockito.mock(CalendarAgentLookup.class);
        CalendarWorkspaceAccess workspaces = Mockito.mock(CalendarWorkspaceAccess.class);
        CalendarOrgAudience org = Mockito.mock(CalendarOrgAudience.class);
        AuthzContext authz = Mockito.mock(AuthzContext.class);
        CalendarAudit audit = Mockito.mock(CalendarAudit.class);
        when(workspaces.isMember(WORKSPACE, MEMBER)).thenReturn(true);
        CalendarAccess access = new CalendarAccess(agents, workspaces, org, authz, audit);

        CalendarSubject calendar = humanCalendar(OWNER, WORKSPACE,
                CalendarVisibility.defaultSettings());
        assertThrows(CpApiException.class,
                () -> access.resolve(MEMBER, calendar, null, null));
        verify(audit, never()).breakGlass(any(), any(), anyString());
    }

    @Test
    void workspaceAudienceProducesBusyOnlyMaskWithoutDetails() {
        CalendarAgentLookup agents = Mockito.mock(CalendarAgentLookup.class);
        CalendarWorkspaceAccess workspaces = Mockito.mock(CalendarWorkspaceAccess.class);
        CalendarOrgAudience org = Mockito.mock(CalendarOrgAudience.class);
        AuthzContext authz = Mockito.mock(AuthzContext.class);
        CalendarAudit audit = Mockito.mock(CalendarAudit.class);
        when(workspaces.isMember(WORKSPACE, MEMBER)).thenReturn(true);
        CalendarAccess access = new CalendarAccess(agents, workspaces, org, authz, audit);

        CalendarSubject calendar = humanCalendar(OWNER, WORKSPACE,
                workspaceBusySettings());
        CalendarAccess.Decision decision = access.resolve(MEMBER, calendar, null, null);

        assertEquals(CalendarAccess.Group.MEMBER, decision.group());
        assertEquals(CalendarVisibility.TIME_BUSY_ONLY, decision.effective().timeVisibility());
        assertFalse(decision.effective().details().title());
        assertFalse(decision.effective().details().participants());
    }

    @Test
    void eventOverrideCannotBroadenTimeOrDetailFields() {
        CalendarVisibility.Settings defaults = CalendarVisibility.defaultSettings();
        CalendarVisibility.Override broadened = new CalendarVisibility.Override(
                CalendarVisibility.TIME_FULL_DETAILS, CalendarVisibility.Details.visible(),
                List.of(CalendarVisibility.AUD_WORKSPACE));
        assertThrows(IllegalArgumentException.class,
                () -> CalendarVisibility.validateNarrowing(defaults, broadened));

        CalendarVisibility.Override narrowed = new CalendarVisibility.Override(
                CalendarVisibility.TIME_NONE, CalendarVisibility.Details.hidden(),
                List.of());
        CalendarVisibility.Override result = CalendarVisibility.validateNarrowing(
                defaults, narrowed);
        assertEquals(CalendarVisibility.TIME_NONE, result.timeVisibility());
    }

    @Test
    void eventOverrideCannotAddAudience() {
        CalendarVisibility.Settings defaults = new CalendarVisibility.Settings(
                CalendarVisibility.TIME_FULL_DETAILS, CalendarVisibility.Details.visible(),
                CalendarVisibility.Management.none(),
                List.of(CalendarVisibility.AUD_OWNER), List.of());
        CalendarVisibility.Override broadened = new CalendarVisibility.Override(
                null, null, List.of(CalendarVisibility.AUD_WORKSPACE));

        assertThrows(IllegalArgumentException.class,
                () -> CalendarVisibility.validateNarrowing(defaults, broadened));
    }

    @Test
    void agentOwnerSeesFullDetailsAndDisabledAgentFailsClosed() {
        CalendarAgentLookup agents = Mockito.mock(CalendarAgentLookup.class);
        CalendarWorkspaceAccess workspaces = Mockito.mock(CalendarWorkspaceAccess.class);
        CalendarOrgAudience org = Mockito.mock(CalendarOrgAudience.class);
        AuthzContext authz = Mockito.mock(AuthzContext.class);
        CalendarAudit audit = Mockito.mock(CalendarAudit.class);
        when(agents.find(AGENT)).thenReturn(Optional.of(
                new CalendarAgentLookup.AgentRef(AGENT, AGENT_OWNER, false)));
        CalendarAccess access = new CalendarAccess(agents, workspaces, org, authz, audit);

        CalendarSubject calendar = agentCalendar(AGENT, null);
        CalendarAccess.Decision ownerDecision = access.resolve(AGENT_OWNER, calendar, null, null);
        assertEquals(CalendarAccess.Group.AGENT, ownerDecision.group());
        assertTrue(ownerDecision.detailsVisible());

        when(agents.find(AGENT)).thenReturn(Optional.of(
                new CalendarAgentLookup.AgentRef(AGENT, AGENT_OWNER, true)));
        CalendarSubject disabledCalendar = agentCalendar(AGENT, null);
        assertThrows(CpApiException.class,
                () -> access.resolve(AGENT_OWNER, disabledCalendar, null, null));
    }

    @Test
    void instanceAdminBreakGlassRequiresReasonAndAudits() {
        CalendarAgentLookup agents = Mockito.mock(CalendarAgentLookup.class);
        CalendarWorkspaceAccess workspaces = Mockito.mock(CalendarWorkspaceAccess.class);
        CalendarOrgAudience org = Mockito.mock(CalendarOrgAudience.class);
        AuthzContext authz = Mockito.mock(AuthzContext.class);
        CalendarAudit audit = Mockito.mock(CalendarAudit.class);
        when(authz.isInstanceAdmin(ADMIN)).thenReturn(true);
        CalendarAccess access = new CalendarAccess(agents, workspaces, org, authz, audit);

        CalendarSubject calendar = humanCalendar(OWNER, null,
                CalendarVisibility.ownerSettings());
        assertThrows(CpApiException.class,
                () -> access.resolve(ADMIN, calendar, null, null));
        verify(audit, never()).breakGlass(any(), any(), any());

        CalendarAccess.Decision decision = access.resolve(ADMIN, calendar, null,
                "incident investigation");
        assertTrue(decision.breakGlass());
        assertTrue(decision.detailsVisible());
        verify(audit).breakGlass(eq(ADMIN), eq(calendar), eq("incident investigation"));
    }

    @Test
    void detailFieldsAreIndependentlyMasked() {
        CalendarEvent row = eventRow();
        CalendarSubject calendar = humanCalendar(OWNER, WORKSPACE,
                detailOnlyTitleSettings());
        row.setCalendarId(calendar.getId());
        CalendarAgentLookup agents = Mockito.mock(CalendarAgentLookup.class);
        CalendarWorkspaceAccess workspaces = Mockito.mock(CalendarWorkspaceAccess.class);
        CalendarOrgAudience org = Mockito.mock(CalendarOrgAudience.class);
        AuthzContext authz = Mockito.mock(AuthzContext.class);
        CalendarAudit audit = Mockito.mock(CalendarAudit.class);
        when(workspaces.isMember(WORKSPACE, MEMBER)).thenReturn(true);
        CalendarAccess access = new CalendarAccess(agents, workspaces, org, authz, audit);
        CalendarRepository repository = Mockito.mock(CalendarRepository.class);
        when(repository.findById(calendar.getId())).thenReturn(Optional.of(calendar));
        CalendarIdentitySupport identity = new CalendarIdentitySupport(
                repository, agents, access, workspaces, audit,
                new tools.jackson.databind.ObjectMapper(),
                noDisclosure());

        CalendarEvent.EventView view = identity.project(MEMBER, row, null);
        assertEquals("Visible title", view.title());
        assertNull(view.description());
        assertTrue(view.participants().isEmpty());
        assertTrue(view.refs().isEmpty());
        assertNull(view.conclusion());
    }

    @Test
    void busyOnlyProjectionDoesNotLeakTitleOrParticipantRefs() {
        CalendarEvent row = eventRow();
        CalendarSubject calendar = humanCalendar(OWNER, WORKSPACE, workspaceBusySettings());
        row.setCalendarId(calendar.getId());
        CalendarAgentLookup agents = Mockito.mock(CalendarAgentLookup.class);
        CalendarWorkspaceAccess workspaces = Mockito.mock(CalendarWorkspaceAccess.class);
        CalendarOrgAudience org = Mockito.mock(CalendarOrgAudience.class);
        AuthzContext authz = Mockito.mock(AuthzContext.class);
        CalendarAudit audit = Mockito.mock(CalendarAudit.class);
        when(workspaces.isMember(WORKSPACE, MEMBER)).thenReturn(true);
        CalendarAccess access = new CalendarAccess(agents, workspaces, org, authz, audit);
        CalendarRepository repository = Mockito.mock(CalendarRepository.class);
        when(repository.findById(calendar.getId())).thenReturn(Optional.of(calendar));
        CalendarIdentitySupport identity = new CalendarIdentitySupport(
                repository, agents, access, workspaces, audit,
                new tools.jackson.databind.ObjectMapper(),
                noDisclosure());

        // busy_only is a busy block, not an event row: the list read must return no row, so
        // the event id, title, participants and refs never reach a workspace member.
        assertNull(identity.project(MEMBER, row, null));
    }

    @Test
    void fourTimeVisibilityLevelsProjectTheDocumentedFields() {
        assertEquals(new CalendarVisibility.Projection(
                        false, false, false, false, false, false, false, false),
                CalendarVisibility.project(timeSettings(CalendarVisibility.TIME_NONE), false));
        assertEquals(new CalendarVisibility.Projection(
                        true, false, false, false, false, false, false, false),
                CalendarVisibility.project(timeSettings(CalendarVisibility.TIME_BUSY_ONLY), false));
        assertEquals(new CalendarVisibility.Projection(
                        true, true, false, false, false, false, false, true),
                CalendarVisibility.project(timeSettings(CalendarVisibility.TIME_TIME_TITLE), false));
        assertEquals(new CalendarVisibility.Projection(
                        true, true, true, true, true, true, true, true),
                CalendarVisibility.project(timeSettings(CalendarVisibility.TIME_FULL_DETAILS),
                        false));
    }

    @Test
    void timeTitleAndNoneNeverReachTheMemberEventRow() {
        CalendarEvent row = eventRow();
        CalendarSubject calendar = humanCalendar(OWNER, WORKSPACE,
                timeSettings(CalendarVisibility.TIME_TIME_TITLE));
        row.setCalendarId(calendar.getId());
        CalendarAgentLookup agents = Mockito.mock(CalendarAgentLookup.class);
        CalendarWorkspaceAccess workspaces = Mockito.mock(CalendarWorkspaceAccess.class);
        CalendarOrgAudience org = Mockito.mock(CalendarOrgAudience.class);
        AuthzContext authz = Mockito.mock(AuthzContext.class);
        CalendarAudit audit = Mockito.mock(CalendarAudit.class);
        when(workspaces.isMember(WORKSPACE, MEMBER)).thenReturn(true);
        CalendarAccess access = new CalendarAccess(agents, workspaces, org, authz, audit);
        CalendarRepository repository = Mockito.mock(CalendarRepository.class);
        when(repository.findById(calendar.getId())).thenReturn(Optional.of(calendar));
        CalendarIdentitySupport identity = new CalendarIdentitySupport(
                repository, agents, access, workspaces, audit,
                new tools.jackson.databind.ObjectMapper(),
                noDisclosure());

        CalendarEvent.EventView titleView = identity.project(MEMBER, row, null);
        assertEquals("Visible title", titleView.title());
        assertNull(titleView.description());
        assertNull(titleView.conclusion());
        assertNull(titleView.actualSource(), "time_title has no provenance");

        calendar.setVisibilityDefault(CalendarVisibility.toJson(
                new tools.jackson.databind.ObjectMapper(),
                timeSettings(CalendarVisibility.TIME_NONE)));
        assertNull(identity.project(MEMBER, row, null), "none returns no event row");
    }

    private static CalendarVisibility.Settings timeSettings(String timeVisibility) {
        return new CalendarVisibility.Settings(
                timeVisibility, CalendarVisibility.Details.visible(),
                CalendarVisibility.Management.none(),
                List.of(CalendarVisibility.AUD_OWNER,
                        CalendarVisibility.AUD_WORKSPACE,
                        CalendarVisibility.AUD_INSTANCE_ADMIN),
                List.of());
    }

    private static CalendarSubject humanCalendar(UUID owner, UUID workspace,
                                                 CalendarVisibility.Settings settings) {
        CalendarSubject row = CalendarSubject.create();
        row.setOwnerPrincipalKind(CalendarSubject.OWNER_HUMAN);
        row.setOwnerPrincipalId(owner);
        row.setWorkspaceId(workspace);
        row.setName("Human calendar");
        row.setTimezone("UTC");
        row.setVisibilityDefault(CalendarVisibility.toJson(
                new tools.jackson.databind.ObjectMapper(), settings));
        row.setDefaultCalendar(true);
        return row;
    }

    private static CalendarSubject agentCalendar(UUID agent, UUID workspace) {
        CalendarSubject row = CalendarSubject.create();
        row.setOwnerPrincipalKind(CalendarSubject.OWNER_AGENT);
        row.setOwnerPrincipalId(agent);
        row.setWorkspaceId(workspace);
        row.setName("Agent calendar");
        row.setTimezone("UTC");
        row.setVisibilityDefault(CalendarVisibility.toJson(
                new tools.jackson.databind.ObjectMapper(),
                CalendarVisibility.defaultSettings()));
        row.setDefaultCalendar(true);
        return row;
    }

    private static CalendarVisibility.Settings workspaceBusySettings() {
        return new CalendarVisibility.Settings(
                CalendarVisibility.TIME_BUSY_ONLY,
                CalendarVisibility.Details.hidden(),
                CalendarVisibility.Management.none(),
                List.of(CalendarVisibility.AUD_OWNER,
                        CalendarVisibility.AUD_WORKSPACE,
                        CalendarVisibility.AUD_INSTANCE_ADMIN),
                List.of());
    }

    private static CalendarVisibility.Settings detailOnlyTitleSettings() {
        return new CalendarVisibility.Settings(
                CalendarVisibility.TIME_FULL_DETAILS,
                new CalendarVisibility.Details(true, false, false, false, false),
                CalendarVisibility.Management.none(),
                List.of(CalendarVisibility.AUD_OWNER,
                        CalendarVisibility.AUD_WORKSPACE,
                        CalendarVisibility.AUD_INSTANCE_ADMIN),
                List.of());
    }

    private static CalendarEvent eventRow() {
        CalendarEvent row = CalendarEvent.create();
        row.setCalendarId(UUID.randomUUID());
        row.setOwnerUserId(OWNER);
        row.setCreatorType(CalendarEvent.CREATOR_HUMAN);
        row.setViewKind(CalendarEvent.VIEW_SCHEDULE);
        row.setStatus(CalendarEvent.STATUS_ACCEPTED);
        row.setTitle("Visible title");
        row.setDescription("Hidden description");
        row.setStartsAt(java.time.Instant.now().plusSeconds(60));
        row.setEndsAt(java.time.Instant.now().plusSeconds(3660));
        row.setTimezone("UTC");
        row.setAvailability(CalendarEvent.AVAILABILITY_BUSY);
        row.setDisturbance(CalendarEvent.DISTURBANCE_ASYNC);
        row.setAgentQuestionPolicy(CalendarEvent.AGENT_QUESTIONS_BLOCKED);
        row.setOccurrenceKey("contract:" + row.getId());
        return row;
    }

    private static CalendarOwnerDisclosure noDisclosure() {
        return new CalendarOwnerDisclosure() {
            @Override
            public boolean mayReadOwnerContent(UUID owner, UUID agent, UUID subject,
                                               String eventId, String reason, String policy) {
                return false;
            }

            @Override
            public boolean mayListOwnerMetadata(UUID owner, UUID agent, UUID subject,
                                                String eventId) {
                return true;
            }
        };
    }
}
