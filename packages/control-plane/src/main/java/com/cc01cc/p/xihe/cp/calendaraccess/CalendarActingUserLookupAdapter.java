package com.cc01cc.p.xihe.cp.calendaraccess;

import com.cc01cc.p.xihe.cp.auth.AgentActingUserContextResolver;
import com.cc01cc.p.xihe.cp.calendar.CalendarActingUserLookup;
import org.springframework.stereotype.Component;
import java.util.Optional;
import java.util.UUID;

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
