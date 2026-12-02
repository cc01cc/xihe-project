package com.cc01cc.p.xihe.cp.calendar;

import com.cc01cc.p.xihe.cp.scheduled.CalendarReminderOccurrence;
import com.cc01cc.p.xihe.cp.scheduled.CalendarReminderOccurrenceLookup;
import org.springframework.stereotype.Component;

import java.util.Optional;
import java.util.UUID;

/** Calendar-side implementation of the scheduled reminder read port. */
@Component
public class CalendarReminderOccurrenceAdapter implements CalendarReminderOccurrenceLookup {

    private final CalendarEventRepository events;

    public CalendarReminderOccurrenceAdapter(CalendarEventRepository events) {
        this.events = events;
    }

    @Override
    public Optional<CalendarReminderOccurrence> find(UUID calendarEventId) {
        return events.findById(calendarEventId).map(CalendarReminderOccurrenceFactory::from);
    }
}
