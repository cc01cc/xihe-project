package com.cc01cc.p.xihe.cp.calendar;

import java.util.Optional;
import java.util.UUID;

/** Read-only principal identity used when an Agent proposes a calendar event. */
public interface CalendarAgentLookup {

    Optional<AgentRef> find(UUID principalId);

    record AgentRef(UUID id, UUID ownerUserId, boolean disabled, String contentVisibilityPolicy) {

        public AgentRef(UUID id, UUID ownerUserId, boolean disabled) {
            this(id, ownerUserId, disabled, null);
        }
    }
}
