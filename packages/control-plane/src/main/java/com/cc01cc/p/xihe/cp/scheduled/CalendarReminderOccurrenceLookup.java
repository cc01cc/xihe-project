package com.cc01cc.p.xihe.cp.scheduled;

import java.util.Optional;
import java.util.UUID;

/** Scheduled-owned calendar read port; the implementation lives in the calendar package. */
public interface CalendarReminderOccurrenceLookup {

    Optional<CalendarReminderOccurrence> find(UUID calendarEventId);
}
