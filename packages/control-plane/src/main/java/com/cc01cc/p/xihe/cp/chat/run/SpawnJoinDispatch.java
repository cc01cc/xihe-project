package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.chat.entity.Session;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * task-2279: dispatch the original parent Run after its last child settles.
 *
 * <p>Deliberately not a continuation child: no new ChatRun, no append_user_turn, no new
 * checkpoint. The same {@code parentRunId} resumes from its latest safe checkpoint with
 * {@code childResults} as the side channel.</p>
 */
final class SpawnJoinDispatch {
    private final ChatController c;

    SpawnJoinDispatch(ChatController c) {
        this.c = c;
    }

    ChatController.DispatchOutcome dispatch(RunDispatchQueue.SpawnJoinResume payload) {
        if (payload.childResults().isEmpty()) {
            return ChatController.DispatchOutcome.refused("child_results_missing");
        }
        try {
            SpawnJoinChildResult.validateForParent(payload.childResults(), null);
        } catch (SpawnJoinChildResult.SpawnJoinValidationException invalid) {
            return ChatController.DispatchOutcome.refused("child_results_invalid:" + invalid.getMessage());
        }
        ChatRunReadService.DispatchRun run = c.chatRunReadService.findDispatchRun(payload.runId()).orElse(null);
        if (run == null) {
            return ChatController.DispatchOutcome.refused("run_missing");
        }
        if (!"queued".equals(run.status())) {
            return ChatController.DispatchOutcome.refused("status_not_dispatchable:" + run.status());
        }
        if (!run.sessionId().equals(payload.sessionId())) {
            return ChatController.DispatchOutcome.refused("session_mismatch");
        }
        Session session;
        try {
            session = c.sessionService.requireCurrent(run.sessionId(), run.userId(), run.workspaceId());
        } catch (com.cc01cc.p.xihe.cp.config.CpApiException e) {
            return ChatController.DispatchOutcome.refused("session_not_dispatchable:" + e.getCode());
        }
        if (session == null || !run.userId().equals(session.getUserId())
                || !run.workspaceId().equals(session.getWorkspaceId())) {
            return ChatController.DispatchOutcome.refused("session_owner_mismatch");
        }
        if (c.agentGraphCheckpoints == null) {
            return ChatController.DispatchOutcome.refused("checkpoint_service_missing");
        }
        com.cc01cc.p.xihe.cp.checkpoint.AgentGraphCheckpointService.ContinuationCheckpointView checkpoint;
        try {
            checkpoint = c.agentGraphCheckpoints.findLatestSafeCheckpointForSourceRun(
                    run.id(), new com.cc01cc.p.xihe.cp.checkpoint.AgentGraphCheckpointService.OwnerRequest(
                            run.sessionId(), run.userId(), run.workspaceId()));
        } catch (com.cc01cc.p.xihe.cp.config.CpApiException e) {
            return ChatController.DispatchOutcome.refused("checkpoint_unavailable:" + e.getCode());
        }
        if (checkpoint == null) {
            return ChatController.DispatchOutcome.refused("checkpoint_missing");
        }
        if (checkpoint.eventSequence() != checkpoint.currentVisibleBranchHead()) {
            return ChatController.DispatchOutcome.refused("checkpoint_stale");
        }
        ChatRunReadService.ContinuationDescriptor descriptor = new ChatRunReadService.ContinuationDescriptor(
                ChatRunContinuationRequest.RESUME_PENDING, run.id(), checkpoint.lineageId(),
                checkpoint.threadId(), checkpoint.checkpointId(), checkpoint.eventSequence(),
                checkpoint.branchId());
        if (!c.activeRunRegistry.claim(run.sessionId(), run.id())) {
            return ChatController.DispatchOutcome.refused("already_claimed");
        }
        if (!acquireLease(run.id())) {
            c.activeRunRegistry.release(run.sessionId(), run.id());
            return ChatController.DispatchOutcome.refused("lease_not_acquired");
        }
        try {
            c.execution.execAsync(run.sessionId(), "", run.provider(), run.model(), run.toolMode(),
                    Map.of(), List.of(), run.userId(), run.workspaceId(), run.id(), run.id(),
                    null, new ChatRunContinuation(descriptor, List.of(), payload.childResults()), null);
            return ChatController.DispatchOutcome.ok();
        } catch (RuntimeException e) {
            release(run.sessionId(), run.id());
            return ChatController.DispatchOutcome.refused(
                    "handoff_failed:" + e.getClass().getSimpleName());
        }
    }

    private boolean acquireLease(String runId) {
        return c.chatRunLifecycleService.tryAcquireLease(
                UUID.fromString(runId), ChatController.INSTANCE_ID,
                Instant.now().plus(ChatController.LEASE_TTL), Instant.now()) > 0;
    }

    private void release(String sessionId, String runId) {
        c.chatRunLifecycleService.releaseLease(UUID.fromString(runId), ChatController.INSTANCE_ID);
        c.activeRunRegistry.release(sessionId, runId);
    }
}
