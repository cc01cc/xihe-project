package com.cc01cc.p.xihe.cp.scheduled;

import java.util.UUID;

/** Scheduled-owned contract used by calendar instead of reading {@code scheduled_tasks} directly. */
public interface ScheduledTaskReferenceLookup {

    boolean existsOwnedBy(UUID scheduledTaskId, UUID ownerUserId, UUID workspaceId);
}
