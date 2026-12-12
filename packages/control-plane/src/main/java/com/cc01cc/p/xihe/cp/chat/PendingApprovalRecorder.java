package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.chat.entity.ChatApproval;
import java.util.Map;

/** Callback the gate slice uses to record a pending approval through its owning service. */
interface PendingApprovalRecorder {
    ChatApproval record(Map<String, Object> payload, String sessionId, String runId,
                        String userId, String workspaceId, String origin);
}
