package com.cc01cc.p.xihe.cp.harness;

import com.cc01cc.p.xihe.cp.harness.HarnessHistoryStore.HarnessSession;
import com.cc01cc.p.xihe.cp.harness.HarnessHistoryStore.Visibility;

/** Visibility rule for private imported history. */
public final class HarnessHistoryAccess {

    private HarnessHistoryAccess() {
    }

    public static boolean visibleTo(HarnessSession session, String viewerPrincipalId) {
        if (session == null || viewerPrincipalId == null || viewerPrincipalId.isBlank()) {
            return false;
        }
        return session.visibility() == Visibility.WORKSPACE_SHARED
                || viewerPrincipalId.equals(session.ownerPrincipalId());
    }
}
