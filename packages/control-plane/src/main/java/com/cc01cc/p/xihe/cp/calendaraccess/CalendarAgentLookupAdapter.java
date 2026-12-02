package com.cc01cc.p.xihe.cp.calendaraccess;

import com.cc01cc.p.xihe.cp.calendar.CalendarAgentLookup;
import com.cc01cc.p.xihe.cp.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.repository.AgentPrincipalRepository;
import org.springframework.stereotype.Component;

import java.util.Optional;
import java.util.UUID;

/** Composition adapter: resolves only the owner/disabled facts a calendar proposal needs. */
@Component
public class CalendarAgentLookupAdapter implements CalendarAgentLookup {

    private final AgentPrincipalRepository principals;

    public CalendarAgentLookupAdapter(AgentPrincipalRepository principals) {
        this.principals = principals;
    }

    @Override
    public Optional<AgentRef> find(UUID principalId) {
        return principals.findById(principalId).map(CalendarAgentLookupAdapter::toRef);
    }

    private static AgentRef toRef(AgentPrincipal principal) {
        return new AgentRef(principal.getId(), uuid(principal.getCreatedByUserId()),
                principal.getDisabledAt() != null);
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
