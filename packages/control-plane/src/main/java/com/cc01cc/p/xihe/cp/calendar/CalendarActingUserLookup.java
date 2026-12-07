package com.cc01cc.p.xihe.cp.calendar;

import java.util.Optional;
import java.util.UUID;

/**
 * task-1920: the verified acting-user fact, stated as a calendar-owned port.
 *
 * <p>The run-token derivation belongs to the auth slice. Declaring the port here and implementing
 * it in {@code cp.calendaraccess} keeps the dependency pointing out of the calendar slice instead
 * of reaching into {@code cp.auth}, which is what closes the {@code auth <-> calendar} slice
 * cycle. Implementations must derive the owner from a already-verified run; a request body must
 * never be able to supply it.</p>
 */
public interface CalendarActingUserLookup {

    /**
     * @throws com.cc01cc.p.xihe.cp.config.CpApiException 403 when an acting-user partition is
     *     declared but the request carries no verified, matching run context
     */
    Optional<UUID> resolveActingUser(UUID agentPrincipalId);
}
