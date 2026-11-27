package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.entity.ChatApproval;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Split out of ChatController (task-1265); reaches the controller through {@code c}. */
class ChatRunApproval {
    private final ChatController c;

    ChatRunApproval(ChatController c) {
        this.c = c;
    }

    void dispatchRelayedEvent(String sessionId, String eventName, String payload,
                                      String runId, String requestId, String userId, String workspaceId,
                                      com.cc01cc.p.xihe.cp.mcp.McpRelayToolRecorder.RunState runState) {
        Object parsedPayload = c.diagnostics.stampRunIdIfAbsent(c.diagnostics.parsePayload(eventName, payload), runId);
        // PLAN-0508 T3.2: durable-before-forward transport persistence. Best-
        // effort by contract — malformed payloads and write failures are logged
        // and the SSE dispatch continues unchanged.
        if ("transport_progress".equals(eventName) || "transport_attempt".equals(eventName)) {
            c.stream.persistTransportTelemetry(eventName, c.diagnostics.asMap(parsedPayload), runId);
        }
        // PLAN-0679 T2.2: same durable-before-forward contract as the transport rows — the
        // fingerprint row is best-effort (a dropped document is reported as not_captured, never as
        // a fake state) and the relay below still runs, so a diagnostics write cannot break a run.
        if (ProviderRequestFingerprintRecorder.EVENT_NAME.equals(eventName)) {
            c.providerRequestFingerprintRecorder.recordFirstDispatch(c.diagnostics.asMap(parsedPayload), runId);
        }
        // PLAN-0464 T2.2：Agent 侧工具事实记账只剩执行域（invocation + agent_tool
        // attempt）；LedgerToolRecorder 及其 operation_* 写入已随本计划删除。
        c.mcpRelayToolRecorder.record(eventName, c.diagnostics.asMap(parsedPayload), runId, requestId, runState);
        if ("approval_request".equals(eventName)) {
            ChatApproval storedApproval = c.approvalService.recordPending(
                    c.diagnostics.asMap(parsedPayload), sessionId, runId, userId, workspaceId);
            // T1.9: an answerer-rejected row is terminal from creation — never park the run or
            // push an approval card for it. The blocked Agent waiter is notified inside the
            // service (best-effort respond), so the run just continues on the failed tool call.
            if (!c.approvalService.isAwaitingAnswer(storedApproval)) {
                ChatController.logger.info("[LIFECYCLE] service=cp event=chat_approval_relay_answerer_rejected requestId={}"
                                + " sessionId={} runId={} state={}",
                        storedApproval.getRequestId(), sessionId, runId, storedApproval.getState());
                return;
            }
            c.lifecycle.transitionRun(runId, List.of("running", "streaming"), "awaiting_approval", null, null, null, 0, 0);

            // Relay the durable canonical Approval row, not the stale Agent payload.
            c.sseManager.send(sessionId, eventName, c.approvalService.payloadFor(storedApproval, false),
                    c.lifecycle.participantIdFor(runId));
            return;
        }
        if ("session_question_asked".equals(eventName)) {
            relayUserQuestion(sessionId, runId, userId, workspaceId, c.diagnostics.asMap(parsedPayload));
            return;
        }
        c.sseManager.send(sessionId, eventName, parsedPayload, c.lifecycle.participantIdFor(runId));
    }

    void relayUserQuestion(String sessionId, String runId, String userId, String workspaceId,
                                   Map<?, ?> payload) {
        Object rawPrompt = payload == null ? null : payload.get("question");
        Instant expiresAt = c.diagnostics.optionalInstant(payload == null ? null : payload.get("expiresAt"));
        UUID askedByParticipant = c.diagnostics.optionalUuid(payload == null ? null : payload.get("askedByParticipantId"));
        com.cc01cc.p.xihe.cp.entity.UserQuestion stored;
        try {
            stored = c.userQuestionService.recordPending(sessionId, runId, userId, workspaceId,
                    rawPrompt == null ? null : String.valueOf(rawPrompt), expiresAt, askedByParticipant);
        } catch (CpApiException refused) {
            ChatController.logger.info("[LIFECYCLE] service=cp event=run_question_relay_refused runId={} code={}",
                    runId, refused.getCode());
            return;
        }
        c.userChannel.questionChanged(stored.getAddresseeUserId().toString(),
                stored.getId().toString(), sessionId, stored.getState());
    }
    record RelayedTerminalEvent(String name, String data) {}
}
