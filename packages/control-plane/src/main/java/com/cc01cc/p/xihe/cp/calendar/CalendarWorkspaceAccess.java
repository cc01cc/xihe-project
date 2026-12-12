package com.cc01cc.p.xihe.cp.calendar;

import java.util.UUID;

public interface CalendarWorkspaceAccess {
    void requireAccessible(UUID workspaceId, UUID userId);
    boolean isMember(UUID workspaceId, UUID userId);
    boolean isAgentBound(UUID workspaceId, UUID agentPrincipalId);
}
