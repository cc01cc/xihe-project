package com.cc01cc.p.xihe.cp.scheduled;

import java.time.Instant;
import java.util.UUID;

/** Stable keys shared by calendar reminder projection, occurrence and event rows. */
public final class CalendarReminderKeys {

    public static final int DEFAULT_OFFSET_SEC = 600;
    public static final int MAX_OFFSET_SEC = 7 * 24 * 60 * 60;
    private static final int MAX_EVENT_KEY = 200;

    private CalendarReminderKeys() {
    }

    public static String eventKey(String occurrenceKey, int offsetSec) {
        String key = "calendar.event.starting_soon:" + occurrenceKey + ":" + offsetSec;
        if (key.length() > MAX_EVENT_KEY) {
            throw new IllegalArgumentException(
                    "calendar reminder event_key exceeds " + MAX_EVENT_KEY + " characters");
        }
        return key;
    }

    static String projectionOccurrenceKey(UUID reminderId, Instant scheduledFor) {
        return "calendar:" + reminderId + ":" + scheduledFor;
    }

    static String projectionRef(UUID reminderId) {
        return "calendar-reminder:" + reminderId;
    }

    static String calendarRef(UUID calendarEventId) {
        return "calendar:" + calendarEventId;
    }
}
