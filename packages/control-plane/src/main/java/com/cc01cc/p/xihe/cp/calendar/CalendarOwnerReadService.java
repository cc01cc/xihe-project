package com.cc01cc.p.xihe.cp.calendar;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.util.UUID;

/**
 * task-2001: the single-event read entry point.
 *
 * <p>Kept separate from {@link CalendarService} so the write/cancel orchestration stays under its
 * file budget. Audience visibility and subject disclosure both remain in
 * {@link CalendarIdentitySupport}; this service only resolves the persisted row and applies the
 * public 404 shape.</p>
 */
@Service
public class CalendarOwnerReadService {

    private final CalendarEventRepository events;
    private final CalendarIdentitySupport identity;

    public CalendarOwnerReadService(CalendarEventRepository events,
                                    CalendarIdentitySupport identity) {
        this.events = events;
        this.identity = identity;
    }

    public CalendarEvent.EventView readOne(String userId, UUID eventId, String reason) {
        UUID actor = CalendarInputs.requireUser(userId);
        CalendarEvent row = events.findById(eventId)
                .orElseThrow(CalendarOwnerReadService::notFound);
        CalendarEvent.EventView view = identity.projectSingle(actor, row, reason);
        if (view == null) {
            throw notFound();
        }
        return view;
    }

    private static CpApiException notFound() {
        return new CpApiException(HttpStatus.NOT_FOUND,
                "CALENDAR_EVENT_NOT_FOUND", "Calendar event not found");
    }
}
