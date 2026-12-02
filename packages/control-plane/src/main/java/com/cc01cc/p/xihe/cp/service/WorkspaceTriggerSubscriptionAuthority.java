package com.cc01cc.p.xihe.cp.service;

import com.cc01cc.p.xihe.cp.policy.RequesterAuthority;
import com.cc01cc.p.xihe.cp.policy.ToolFaceRegistry;
import com.cc01cc.p.xihe.cp.trigger.HumanNotificationStore;
import com.cc01cc.p.xihe.cp.trigger.TriggerSubscriptionAuthorityPort;
import org.springframework.stereotype.Component;

import java.util.UUID;

/** Workspace-owned authority adapter for trigger subscription management. */
@Component
public class WorkspaceTriggerSubscriptionAuthority implements TriggerSubscriptionAuthorityPort {

    private final WorkspaceService workspaces;
    private final RequesterAuthority requesterAuthority;
    private final HumanNotificationStore notifications;

    public WorkspaceTriggerSubscriptionAuthority(WorkspaceService workspaces,
                                                 RequesterAuthority requesterAuthority,
                                                 HumanNotificationStore notifications) {
        this.workspaces = workspaces;
        this.requesterAuthority = requesterAuthority;
        this.notifications = notifications;
    }

    @Override
    public void requireWorkspace(UUID workspaceId, UUID callerId) {
        workspaces.requireAccessibleWorkspace(workspaceId.toString(), callerId.toString());
    }

    @Override
    public boolean canSelfManage(UUID callerId, UUID workspaceId) {
        return requesterAuthority.holdsActionAtom(
                callerId, ToolFaceRegistry.ACTION_AUTOMATION_SELF_MANAGE, workspaceId);
    }

    @Override
    public boolean canManage(UUID callerId, UUID workspaceId) {
        return requesterAuthority.holdsActionAtom(
                callerId, ToolFaceRegistry.ACTION_AUTOMATION_MANAGE, workspaceId);
    }

    @Override
    public boolean activeAgent(UUID workspaceId, UUID ownerId) {
        return notifications.activeAgent(workspaceId, ownerId);
    }
}
