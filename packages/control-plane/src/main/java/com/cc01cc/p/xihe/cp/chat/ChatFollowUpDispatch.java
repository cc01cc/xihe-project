package com.cc01cc.p.xihe.cp.chat;

import java.util.List;
import java.util.UUID;

/**
 * task-1265 split regression: the Follow-up queue commits the child Run and publishes
 * {@link FollowUpChildAdmittedEvent}, but the dispatch listener was dropped from the controller.
 * A child therefore stayed {@code accepted} forever and the FIFO never advanced.
 *
 * <p>Kept out of {@link ChatRunLifecycle} so the lifecycle class stays inside the 500-line
 * checkstyle bound; the listener in {@link ChatController} delegates here.
 */
class ChatFollowUpDispatch {
    private final ChatController c;

    ChatFollowUpDispatch(ChatController c) {
        this.c = c;
    }

    void dispatch(FollowUpChildAdmittedEvent event) {
        String runId = event.childRunId();
        ChatRunReadService.DispatchRun run = c.chatRunReadService.findDispatchRun(runId).orElse(null);
        if (run == null) {
            ChatController.logger.error("[LIFECYCLE] service=cp event=follow_up_child_dispatch_failed "
                    + "sessionId={} runId={} reason=run_missing", event.sessionId(), runId);
            return;
        }
        try {
            MessageReadService.DispatchMessage message = c.messageReadService
                    .findDispatchMessage(run.userMessageId())
                    .orElseThrow(() -> new IllegalStateException("Admitted Follow-up Message is missing"));
            List<com.cc01cc.p.xihe.cp.files.dto.AttachmentInfo> attachments =
                    c.chatAttachmentService.resolveAdmittedMessageAttachments(message.attachments());
            if (!c.activeRunRegistry.claim(event.sessionId(), runId)) {
                ChatController.logger.info("[LIFECYCLE] service=cp event=follow_up_child_dispatch_skipped "
                                + "sessionId={} runId={} reason=already_claimed",
                        event.sessionId(), runId);
                return;
            }
            ChatController.logger.info("[LIFECYCLE] service=cp event=follow_up_child_dispatch_started "
                            + "sessionId={} runId={} queueItemId={} attachments={}",
                    event.sessionId(), runId, event.queueItemId(), attachments.size());
            c.execution.execAsync(event.sessionId(), message.content(), run.provider(), run.model(),
                    run.toolMode(), event.toolTimeouts(), attachments, run.userId(), run.workspaceId(),
                    UUID.randomUUID().toString(), runId, null, null, null);
        } catch (Exception e) {
            ChatController.logger.error("[LIFECYCLE] service=cp event=follow_up_child_dispatch_failed "
                            + "sessionId={} runId={} failureType={}",
                    event.sessionId(), runId, e.getClass().getSimpleName(), e);
            fail(event.sessionId(), runId);
        }
    }

    private void fail(String sessionId, String runId) {
        try {
            c.chatRunLifecycleService.transition(runId, List.of("accepted"), "ambiguous",
                    "dispatch_failed", "FOLLOW_UP_DISPATCH_FAILED",
                    "The admitted Follow-up could not be dispatched; it will not be replayed",
                    0, 0, null);
        } catch (RuntimeException e) {
            ChatController.logger.error("[LIFECYCLE] service=cp event="
                            + "follow_up_dispatch_failure_terminalization_failed sessionId={} runId={} failureType={}",
                    sessionId, runId, e.getClass().getSimpleName(), e);
        } finally {
            c.lifecycle.releaseRun(sessionId, runId, "follow_up_dispatch_failed");
        }
    }
}
