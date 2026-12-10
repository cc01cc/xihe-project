package com.cc01cc.p.xihe.cp.calendaraccess;

import com.cc01cc.p.xihe.cp.calendar.CalendarRunLookup;
import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
import com.cc01cc.p.xihe.cp.chat.repository.ChatRunRepository;
import org.springframework.stereotype.Component;

import java.util.Optional;
import java.util.UUID;

/** Composition adapter: reads only the run fields the calendar projection needs. */
@Component
public class CalendarRunLookupAdapter implements CalendarRunLookup {

    private final ChatRunRepository runs;

    public CalendarRunLookupAdapter(ChatRunRepository runs) {
        this.runs = runs;
    }

    @Override
    public Optional<RunRef> find(UUID runId) {
        return runs.findById(runId).map(CalendarRunLookupAdapter::toRef);
    }

    private static RunRef toRef(ChatRun run) {
        return new RunRef(run.getId(), uuid(run.getUserId()), uuid(run.getWorkspaceId()));
    }

    private static UUID uuid(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return UUID.fromString(value);
        } catch (IllegalArgumentException malformed) {
            return null;
        }
    }
}
