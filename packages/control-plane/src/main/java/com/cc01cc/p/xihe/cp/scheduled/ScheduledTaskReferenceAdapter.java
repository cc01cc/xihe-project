package com.cc01cc.p.xihe.cp.scheduled;

import org.springframework.stereotype.Component;

import java.util.UUID;

@Component
public class ScheduledTaskReferenceAdapter implements ScheduledTaskReferenceLookup {

    private final ScheduledTaskRepository scheduledTasks;

    public ScheduledTaskReferenceAdapter(ScheduledTaskRepository scheduledTasks) {
        this.scheduledTasks = scheduledTasks;
    }

    @Override
    public boolean existsOwnedBy(UUID scheduledTaskId, UUID ownerUserId, UUID workspaceId) {
        if (scheduledTaskId == null || ownerUserId == null) {
            return false;
        }
        return scheduledTasks.findById(scheduledTaskId)
                .filter(task -> ownerUserId.equals(task.getUserId()))
                .filter(task -> workspaceId == null
                        || workspaceId.equals(task.getWorkspaceId()))
                .isPresent();
    }
}
