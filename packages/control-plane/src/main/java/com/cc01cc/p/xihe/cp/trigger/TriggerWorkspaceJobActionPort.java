package com.cc01cc.p.xihe.cp.trigger;

import com.cc01cc.p.xihe.cp.event.TriggerRecords;

import java.util.List;

/** Consumer-owned admission and dispatch surface for start_workspace_job. */
public interface TriggerWorkspaceJobActionPort {

    record StartRequest(String ownerPrincipalId, String workspaceId,
                        TriggerRecords.EventFact event, String command, List<String> args,
                        String cwd, Long timeoutSecs, String scope,
                        String idempotencyKey) {
    }

    TriggerActionPortResult start(StartRequest request);
}
