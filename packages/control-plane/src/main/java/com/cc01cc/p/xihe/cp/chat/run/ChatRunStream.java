package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.entity.ChatRunTransportAttempt;
import com.fasterxml.jackson.databind.JsonNode;
import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

/** Split out of ChatController (task-1265); reaches the controller through {@code c}. */
class ChatRunStream {
    private final ChatController c;

    ChatRunStream(ChatController c) {
        this.c = c;
    }

    StreamRelayResult relayAgentStream(String sessionId, InputStream agentStream, String requestId,
                                       String runId, String userId, String workspaceId,
                                       AtomicBoolean approvalInFlight, boolean suppressOverflowError)
            throws Exception {
        ChatRunRelayState st = new ChatRunRelayState();
        st.runState = com.cc01cc.p.xihe.cp.mcp.McpRelayToolRecorder.RunState.create();
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(agentStream, StandardCharsets.UTF_8))) {
            String eventName = "message";
            StringBuilder data = new StringBuilder();
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isBlank()) {
                    st.eventIndex += 1;
                    flushEvent(st, sessionId, requestId, runId, userId, workspaceId, approvalInFlight,
                            suppressOverflowError, eventName, data.toString());
                    eventName = "message";
                    data.setLength(0);
                    continue;
                }
                if (line.startsWith("event:")) {
                    eventName = line.substring("event:".length()).trim();
                    continue;
                }
                if (line.startsWith("data:")) {
                    if (data.length() > 0) {
                        data.append('\n');
                    }
                    data.append(line.substring("data:".length()).trim());
                }
            }
            if (data.length() > 0) {
                st.eventIndex += 1;
            }
            flushTail(st, sessionId, requestId, runId, userId, workspaceId, suppressOverflowError,
                    eventName, data.toString());
        }
        if (!st.doneSeen) {
            ChatController.logger.warn("[LIFECYCLE] service=cp event=chat_run_missing_done requestId={} sessionId={} runId={} errorCode=AGENT_DONE_MISSING",
                    requestId, sessionId, runId);
            boolean suppressSyntheticDone = suppressOverflowError && "CONTEXT_OVERFLOW".equals(st.errorCode);
            if (!suppressSyntheticDone) {
                st.terminalEvents.add(new ChatRunApproval.RelayedTerminalEvent("done",
                        "{\"type\":\"done\",\"outcome\":\"ambiguous\",\"synthetic\":true}"));
                st.outcome = "ambiguous";
            }
            st.eventCounts.put("done", 1);
        }
        ChatController.logger.info("[LIFECYCLE] service=cp event=chat_stream_relay_finished requestId={} sessionId={} runId={} tokenCount={} assistantChars={}",
                requestId, sessionId, runId, st.eventCounts.getOrDefault("token", 0),
                st.assistantContent.length());
        int usageTotal = st.usageData != null
                ? c.diagnostics.intValue(st.usageData.get("totalTokens"), st.eventCounts.getOrDefault("token", 0))
                : st.eventCounts.getOrDefault("token", 0);
        return new StreamRelayResult(st.assistantContent.toString(), st.reasoningContent.toString(),
                st.outcome, st.errorCode, st.budgetDimension, usageTotal, List.copyOf(st.terminalEvents),
                st.runState, st.usageEnvelope, st.contextTruncation);
    }

    void flushEvent(ChatRunRelayState st, String sessionId, String requestId, String runId,
                            String userId, String workspaceId, AtomicBoolean approvalInFlight,
                            boolean suppressOverflowError, String eventName, String data) {
        recordStreamEvent(st.eventCounts, eventName, data.length(), requestId, sessionId, runId, st.eventIndex);
        boolean isDone = "done".equals(eventName);
        st.doneSeen = st.doneSeen || isDone;
        if ("approval_request".equals(eventName)) {
            st.awaitingApprovalSeen = true;
            approvalInFlight.set(true);
        }
        if (!st.streamingMarked && ("token".equals(eventName) || "message".equals(eventName))) {
            c.lifecycle.transitionRun(runId, List.of("running", "awaiting_approval"), "streaming",
                    null, null, null, 0, 0);
            st.streamingMarked = true;
        }
        collectEventContent(st.assistantContent, st.reasoningContent, eventName, data);
        if ("usage".equals(eventName)) {
            Object usagePayload = c.diagnostics.parsePayload(eventName, data);
            Object enriched = mapUsageCost(runId, usagePayload);
            st.usageEnvelope = enriched instanceof Map<?, ?> map ? map : null;
            if (st.usageEnvelope != null) {
                c.sseManager.send(sessionId, "usage", st.usageEnvelope, c.lifecycle.participantIdFor(runId));
            }
            st.usageData = c.diagnostics.asMap(usagePayload).get("usage") instanceof Map<?, ?> u ? u : null;
            return;
        }
        if ("error".equals(eventName)) {
            Map<?, ?> errorPayload = c.diagnostics.asMap(c.diagnostics.parsePayload(eventName, data));
            st.errorCode = c.diagnostics.stringValue(errorPayload, "code");
            st.budgetDimension = c.diagnostics.budgetDimensionPreserving(errorPayload, st.budgetDimension);
            String eventOutcome = c.diagnostics.stringValue(errorPayload, "outcome");
            st.outcome = "ambiguous".equals(eventOutcome)
                    ? "ambiguous" : st.assistantContent.isEmpty() ? "error" : "partial";
            if (suppressOverflowError && "CONTEXT_OVERFLOW".equals(st.errorCode)) {
                return;
            }
        } else if (isDone) {
            applyDone(st, data);
        }
        boolean suppressThisEvent = suppressOverflowError && "CONTEXT_OVERFLOW".equals(st.errorCode)
                && ("error".equals(eventName) || isDone);
        if (suppressThisEvent) {
            return;
        }
        if (isDone || "error".equals(eventName)) {
            st.terminalEvents.add(new ChatRunApproval.RelayedTerminalEvent(eventName, data));
        } else {
            c.approval.dispatchRelayedEvent(sessionId, eventName, data, runId, requestId,
                    userId, workspaceId, st.runState);
        }
    }

    void applyDone(ChatRunRelayState st, String data) {
        Map<?, ?> donePayload = c.diagnostics.asMap(c.diagnostics.parsePayload("done", data));
        st.contextTruncation = c.diagnostics.contextTruncationOf(donePayload, st.contextTruncation);
        String doneOutcome = c.diagnostics.stringValue(donePayload, "outcome");
        String doneErrorCode = c.diagnostics.stringValue(donePayload, "errorCode");
        if (doneErrorCode != null) {
            st.errorCode = doneErrorCode;
            st.budgetDimension = c.diagnostics.budgetDimensionPreserving(donePayload, st.budgetDimension);
            String doneOutcomeValue = c.diagnostics.stringValue(donePayload, "outcome");
            st.outcome = "ambiguous".equals(doneOutcomeValue)
                    ? "ambiguous" : st.assistantContent.isEmpty() ? "error" : "partial";
        } else if (doneOutcome != null) {
            st.outcome = doneOutcome;
        }
    }

    void flushTail(ChatRunRelayState st, String sessionId, String requestId, String runId,
                           String userId, String workspaceId, boolean suppressOverflowError,
                           String eventName, String data) {
        recordStreamEvent(st.eventCounts, eventName, data.length(), requestId, sessionId, runId, st.eventIndex);
        boolean isDone = "done".equals(eventName);
        st.doneSeen = st.doneSeen || isDone;
        if (!st.streamingMarked && ("token".equals(eventName) || "message".equals(eventName))) {
            c.lifecycle.transitionRun(runId, List.of("running", "awaiting_approval"), "streaming",
                    null, null, null, 0, 0);
            st.streamingMarked = true;
        }
        collectEventContent(st.assistantContent, st.reasoningContent, eventName, data);
        if ("error".equals(eventName)) {
            Map<?, ?> errorPayload = c.diagnostics.asMap(c.diagnostics.parsePayload(eventName, data));
            st.errorCode = c.diagnostics.stringValue(errorPayload, "code");
            st.budgetDimension = c.diagnostics.budgetDimension(errorPayload);
            String eventOutcome = c.diagnostics.stringValue(errorPayload, "outcome");
            st.outcome = "ambiguous".equals(eventOutcome)
                    ? "ambiguous" : st.assistantContent.isEmpty() ? "error" : "partial";
        } else if (isDone) {
            applyDone(st, data);
        }
        boolean suppressTail = suppressOverflowError && "CONTEXT_OVERFLOW".equals(st.errorCode);
        if (suppressTail) {
            return;
        }
        if (isDone || "error".equals(eventName)) {
            st.terminalEvents.add(new ChatRunApproval.RelayedTerminalEvent(eventName, data));
        } else {
            c.approval.dispatchRelayedEvent(sessionId, eventName, data, runId, requestId,
                    userId, workspaceId, st.runState);
        }
    }

    void recordStreamEvent(Map<String, Integer> eventCounts, String eventName, int payloadLength,
                                   String requestId, String sessionId, String runId, int eventIndex) {
        if (payloadLength <= 0) {
            return;
        }
        eventCounts.merge(eventName, 1, Integer::sum);
        ChatController.logger.debug("[LIFECYCLE] service=cp event=chat_stream_event_received requestId={} sessionId={} runId={} eventIndex={} eventName={} payloadLength={}",
                requestId, sessionId, runId, eventIndex, eventName, payloadLength);
    }

    record StreamRelayResult(String assistantContent, String reasoningContent, String outcome,
                             String errorCode, String budgetDimension, int tokenCount,
                             List<ChatRunApproval.RelayedTerminalEvent> terminalEvents,
                             com.cc01cc.p.xihe.cp.mcp.McpRelayToolRecorder.RunState runState,
                             Map<?, ?> usageEnvelope, JsonNode agentContextTruncation) {
    }

    void collectEventContent(StringBuilder text, StringBuilder reasoning,
                                    String eventName, String payload) {
        if (payload == null || payload.isBlank()) {
            return;
        }
        // Agent emits token/tool_call/tool_result/done; UI expects token for text.
        // Accumulate assistant text from token and legacy message events; ignore tool/status/done.
        if (!"token".equals(eventName) && !"message".equals(eventName)) {
            return;
        }
        Object parsed = c.diagnostics.parsePayload(eventName, payload);
        if (parsed instanceof Map<?, ?> map) {
            boolean reasoningEvent = "reasoning".equals(map.get("hint"));
            Object content = map.get("content");
            StringBuilder target = reasoningEvent ? reasoning : text;
            if (content instanceof String s && !s.isBlank()) {
                target.append(s);
            } else if (content instanceof java.util.List<?> list) {
                for (Object item : list) {
                    if (item instanceof String str) {
                        target.append(str);
                    } else if (item instanceof Map<?, ?> block) {
                        Object textBlock = block.get("text");
                        if (textBlock instanceof String t && !t.isBlank()) {
                            target.append(t);
                        }
                    }
                }
            }
        } else if (parsed instanceof String s) {
            text.append(s);
        }
    }

    void dispatchEvent(String sessionId, String eventName, String payload) {
        if (payload == null || payload.isBlank()) {
            return;
        }

        Object parsedPayload = c.diagnostics.parsePayload(eventName, payload);
        c.sseManager.send(sessionId, eventName, parsedPayload, null);
    }

    Object mapUsageCost(String runId, Object parsedPayload) {
        try {
            Map<?, ?> envelope = c.diagnostics.asMap(parsedPayload);
            Map<?, ?> usage = c.diagnostics.asMap(envelope.get("usage"));
            if (usage.isEmpty()) {
                return parsedPayload;
            }
            String model = c.diagnostics.stringValue(usage, "model");
            if (model == null) {
                // Pre-0343 payloads without a model key stay verbatim (spec
                // §2.2 legacy rows: aggregation handles them, no alert).
                return parsedPayload;
            }
            Map<String, Object> usageCopy = new java.util.HashMap<>();
            for (Map.Entry<?, ?> entry : usage.entrySet()) {
                usageCopy.put(String.valueOf(entry.getKey()), entry.getValue());
            }
            Map<String, Object> mapped = c.usageCostMapper.withCost(model, usageCopy, runId);
            Map<String, Object> envelopeOut = new java.util.HashMap<>();
            for (Map.Entry<?, ?> entry : envelope.entrySet()) {
                envelopeOut.put(String.valueOf(entry.getKey()), entry.getValue());
            }
            envelopeOut.put("usage", mapped);
            return envelopeOut;
        } catch (Exception e) {
            ChatController.logger.warn("[LIFECYCLE] service=cp event=usage_cost_mapping_failed runId={} error={}", runId, e.getMessage());
            return parsedPayload;
        }
    }

    void persistTransportTelemetry(String eventName, Map<?, ?> payload, String runId) {
        try {
            UUID attemptId = UUID.fromString(c.diagnostics.requiredString(payload, "attemptId"));
            long sequence = c.diagnostics.requiredLong(payload, "seq");
            Instant startedAt = Instant.parse(c.diagnostics.requiredString(payload, "startedAt"));
            if ("transport_progress".equals(eventName)) {
                String stage = c.diagnostics.requiredString(payload, "stage");
                long elapsedMs = c.diagnostics.requiredLong(payload, "elapsedMs");
                if (ChatRunTransportAttempt.STAGE_ATTEMPT_STARTED.equals(stage)) {
                    c.chatRunTransportService.startAttempt(runId, attemptId, sequence, startedAt);
                }
                c.chatRunTransportService.recordProgress(runId, attemptId, sequence, stage, elapsedMs);
                return;
            }
            String outcome = c.diagnostics.requiredString(payload, "outcome");
            Instant endedAt = Instant.parse(c.diagnostics.requiredString(payload, "endedAt"));
            long durationMs = c.diagnostics.requiredLong(payload, "durationMs");
            Long firstChunkMs = c.diagnostics.nullableLong(payload, "firstChunkMs");
            Long chunkCount = c.diagnostics.nullableLong(payload, "chunkCount");
            Object errorSlot = payload.get("errorCode");
            String errorCode = errorSlot instanceof String string ? string : null;
            Integer providerHttpStatus = errorSlot instanceof Number number ? number.intValue() : null;
            c.chatRunTransportService.completeAttempt(runId, attemptId, sequence,
                    new ChatRunTransportService.AttemptCompletion(
                            outcome, startedAt, endedAt, durationMs,
                            errorCode, providerHttpStatus, firstChunkMs, chunkCount));
        } catch (RuntimeException e) {
            ChatController.logger.warn("[LIFECYCLE] service=cp event=transport_telemetry_dropped eventName={} runId={} reason={}",
                    eventName, runId, e.getMessage());
        }
    }
}
