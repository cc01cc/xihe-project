package com.cc01cc.p.xihe.cp.calendaraccess;

import com.cc01cc.p.xihe.cp.auth.AgentActingUserContextResolver;
import com.cc01cc.p.xihe.cp.calendar.CalendarActingUserLookup;
import org.springframework.stereotype.Component;

import java.util.Optional;
import java.util.UUID;

/**
 * Composition adapter: maps the calendar slice's port onto the auth slice's verified
 * run-token derivation. The arrow points {@code calendaraccess -> auth}, so the calendar slice
 * no longer depends on {@code cp.auth} directly.
 */
@Component
public class CalendarActingUserLookupAdapter implements CalendarActingUserLookup {

    private final AgentActingUserContextResolver actingUsers;

    public CalendarActingUserLookupAdapter(AgentActingUserContextResolver actingUsers) {
        this.actingUsers = actingUsers;
    }

    @Override
    public Optional<UUID> resolveActingUser(UUID agentPrincipalId) {
        return actingUsers.resolveForPrincipal(agentPrincipalId)
                .map(AgentActingUserContextResolver.ActingUserContext::actingForUserId);
    }
}
