package com.cc01cc.p.xihe.cp.calendaraccess;

import com.cc01cc.p.xihe.cp.calendar.CalendarAgentLookup;
import com.cc01cc.p.xihe.cp.principal.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.principal.repository.AgentPrincipalRepository;
import org.springframework.stereotype.Component;

import java.util.Optional;
import java.util.UUID;

/** Composition adapter: resolves only the owner/disabled facts a calendar proposal needs. */
@Component
public class CalendarAgentLookupAdapter implements CalendarAgentLookup {

    private final AgentPrincipalRepository principals;
    private final com.cc01cc.p.xihe.cp.auth.repository.UserRepository users;

    public CalendarAgentLookupAdapter(AgentPrincipalRepository principals,
                                      com.cc01cc.p.xihe.cp.auth.repository.UserRepository users) {
        this.principals = principals;
        this.users = users;
    }

    @Override
    public Optional<AgentRef> find(UUID principalId) {
        return principals.findById(principalId).map(this::toRef);
    }

    private AgentRef toRef(AgentPrincipal principal) {
        UUID owner = principal.getAgentOwnerUserId();
        // D-2002: createdByUserId is provenance only. An owner that does not resolve to an ACTIVE
        // human fails closed, so a calendar proposal can never fall back to the creator.
        boolean ownerUsable = owner != null
                && users.findById(owner).filter(com.cc01cc.p.xihe.cp.auth.entity.User::isUsable).isPresent();
        return new AgentRef(principal.getId(), ownerUsable ? owner : null,
                principal.getDisabledAt() != null, principal.getContentVisibilityPolicy());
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
