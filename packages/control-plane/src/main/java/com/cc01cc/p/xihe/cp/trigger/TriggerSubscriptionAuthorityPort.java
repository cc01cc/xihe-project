package com.cc01cc.p.xihe.cp.trigger;

import java.util.UUID;

/** Workspace/authority operations used by trigger surfaces (subscription management and applies). */
public interface TriggerSubscriptionAuthorityPort {

    void requireWorkspace(UUID workspaceId, UUID callerId);

    boolean canSelfManage(UUID callerId, UUID workspaceId);

    boolean canManage(UUID callerId, UUID workspaceId);

    boolean activeAgent(UUID workspaceId, UUID ownerId);
}
