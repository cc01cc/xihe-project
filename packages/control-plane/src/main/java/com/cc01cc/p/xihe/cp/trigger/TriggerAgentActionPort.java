package com.cc01cc.p.xihe.cp.trigger;

import com.cc01cc.p.xihe.cp.event.TriggerRecords;

import java.util.Optional;
import java.util.UUID;

/** Consumer-owned admission surface for start_agent_run and wake_agent. */
public interface TriggerAgentActionPort {

    record SessionView(UUID id, String userId, String workspaceId) {
    }

    record StartRunRequest(String ownerPrincipalKind, UUID ownerPrincipalId,
                           TriggerRecords.EventFact event, SessionView session,
                           String prompt, String idempotencyKey) {
    }

    record WakeRequest(String ownerPrincipalKind, UUID ownerPrincipalId,
                       TriggerRecords.EventFact event, UUID participantId,
                       String idempotencyKey) {
    }

    Optional<SessionView> findSession(UUID sessionId);

    TriggerActionPortResult startRun(StartRunRequest request);

    TriggerActionPortResult wake(WakeRequest request);
}
