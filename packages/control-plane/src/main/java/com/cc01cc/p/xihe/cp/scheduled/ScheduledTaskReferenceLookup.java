package com.cc01cc.p.xihe.cp.scheduled;

import java.util.UUID;

public interface ScheduledTaskReferenceLookup {
    boolean existsOwnedBy(UUID scheduledTaskId, UUID ownerUserId, UUID workspaceId);
}
