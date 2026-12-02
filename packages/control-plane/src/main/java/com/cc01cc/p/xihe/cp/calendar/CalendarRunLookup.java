package com.cc01cc.p.xihe.cp.calendar;

import java.util.Optional;
import java.util.UUID;

/** Read-only run identity used when a calendar actual references a run. */
public interface CalendarRunLookup {

    Optional<RunRef> find(UUID runId);

    record RunRef(UUID id, UUID ownerUserId, UUID workspaceId) {
    }
}
