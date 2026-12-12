package com.cc01cc.p.xihe.cp.calendar;

import java.util.Optional;
import java.util.UUID;

public interface CalendarActingUserLookup {
    Optional<UUID> resolveActingUser(UUID agentPrincipalId);
}
