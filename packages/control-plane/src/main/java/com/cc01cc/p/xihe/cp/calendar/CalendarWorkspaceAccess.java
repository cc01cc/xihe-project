package com.cc01cc.p.xihe.cp.calendar;

import java.util.UUID;

/** Workspace facts the calendar domain needs, without depending on the workspace slice. */
public interface CalendarWorkspaceAccess {

    void requireAccessible(UUID workspaceId, UUID userId);

    boolean isMember(UUID workspaceId, UUID userId);

    boolean isAgentBound(UUID workspaceId, UUID agentPrincipalId);
}
