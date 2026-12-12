package com.cc01cc.p.xihe.cp.scheduled;

import java.util.UUID;

public interface CalendarReminderCommands {
    void arm(CalendarReminderOccurrence occurrence);
    void arm(UUID calendarEventId, int offsetSec);
    void arm(CalendarReminderOccurrence occurrence, int offsetSec);
    void cancel(UUID calendarEventId, String reason);
    void reschedule(CalendarReminderOccurrence occurrence);
}
