package com.cc01cc.p.xihe.cp.calendar;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.ObjectMapper;

import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** task-2201 / WUI-032: default calendar names use the subject's display name. */
class CalendarDefaultNameTest {

    @Test
    void humanDefaultUsesTheSubjectName() {
        UUID owner = UUID.randomUUID();
        CalendarRepository calendars = mock(CalendarRepository.class);
        CalendarDisplayNameDirectory names = mock(CalendarDisplayNameDirectory.class);
        when(names.find(CalendarSubject.OWNER_HUMAN, owner)).thenReturn(Optional.of("Admin"));
        when(calendars.findFirstByOwnerPrincipalKindAndOwnerPrincipalIdAndDefaultCalendarTrue(
                CalendarSubject.OWNER_HUMAN, owner)).thenReturn(Optional.empty());
        when(calendars.saveAndFlush(any(CalendarSubject.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));
        CalendarIdentitySupport identity = identity(calendars, names);

        identity.ensureHumanDefault(owner);

        assertEquals("Admin 的日历", savedCalendar(calendars).getName());
    }

    @Test
    void agentDefaultUsesThePrincipalName() {
        UUID owner = UUID.randomUUID();
        CalendarRepository calendars = mock(CalendarRepository.class);
        CalendarDisplayNameDirectory names = mock(CalendarDisplayNameDirectory.class);
        when(names.find(CalendarSubject.OWNER_AGENT, owner)).thenReturn(Optional.of("Lead"));
        when(calendars.findFirstByOwnerPrincipalKindAndOwnerPrincipalIdAndDefaultCalendarTrue(
                CalendarSubject.OWNER_AGENT, owner)).thenReturn(Optional.empty());
        when(calendars.saveAndFlush(any(CalendarSubject.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));
        CalendarIdentitySupport identity = identity(calendars, names);

        identity.ensureAgentDefault(owner);

        assertEquals("Lead 的日历", savedCalendar(calendars).getName());
    }

    @Test
    void missingNameFallsBackToTheShortOwnerId() {
        UUID owner = UUID.randomUUID();
        CalendarRepository calendars = mock(CalendarRepository.class);
        CalendarDisplayNameDirectory names = mock(CalendarDisplayNameDirectory.class);
        when(names.find(CalendarSubject.OWNER_HUMAN, owner)).thenReturn(Optional.empty());
        when(calendars.findFirstByOwnerPrincipalKindAndOwnerPrincipalIdAndDefaultCalendarTrue(
                CalendarSubject.OWNER_HUMAN, owner)).thenReturn(Optional.empty());
        when(calendars.saveAndFlush(any(CalendarSubject.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));
        CalendarIdentitySupport identity = identity(calendars, names);

        identity.ensureHumanDefault(owner);

        assertEquals(owner.toString().substring(0, 8) + " 的日历",
                savedCalendar(calendars).getName());
    }

    private static CalendarIdentitySupport identity(CalendarRepository calendars,
                                                    CalendarDisplayNameDirectory names) {
        return new CalendarIdentitySupport(
                calendars,
                mock(CalendarAgentLookup.class),
                mock(CalendarAccess.class),
                mock(CalendarWorkspaceAccess.class),
                mock(CalendarAudit.class),
                new ObjectMapper(),
                mock(CalendarOwnerDisclosure.class),
                names);
    }

    private static CalendarSubject savedCalendar(CalendarRepository calendars) {
        ArgumentCaptor<CalendarSubject> captured = ArgumentCaptor.forClass(CalendarSubject.class);
        verify(calendars).saveAndFlush(captured.capture());
        return captured.getValue();
    }
}
