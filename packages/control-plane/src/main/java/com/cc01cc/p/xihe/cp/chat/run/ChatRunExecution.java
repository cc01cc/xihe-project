package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.context.summary.SummaryProvider;
import com.cc01cc.p.xihe.cp.event.EventKeys;
import com.cc01cc.p.xihe.cp.chat.service.SessionParticipantService;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.slf4j.MDC;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;

final class ChatRunExecution {
    private final ChatController c;
    ChatRunExecution(ChatController c) {
        this.c = c;
    }
    void execAsync(String sessionId, String content, String provider, String model, String toolMode,
                   Map<String, Integer> toolTimeouts,
                   List<com.cc01cc.p.xihe.cp.files.dto.AttachmentInfo> attachments,
                   String userId, String workspaceId, String requestId, String runId,
                   com.cc01cc.p.xihe.cp.chat.ChatProviderLeasePort.Admission admission,
                   ChatRunContinuation continuationContext,
                   SessionParticipantService.Responder responder) {
        final SessionParticipantService.Responder effectiveResponder = responder != null
                ? responder
                : c.sessionParticipantService.responderFor(UUID.fromString(sessionId), null);
        if (responder == null && effectiveResponder != null) {
            ChatController.logger.info("[LIFECYCLE] service=cp event=derived_dispatch_primary_resolved sessionId={} runId={} participantId={}",
                    sessionId, runId, effectiveResponder.participantId());
        }
        ChatRunExecContext ctx = new ChatRunExecContext(sessionId, content, provider, model,
                toolMode, toolTimeouts, attachments, userId, workspaceId, requestId, runId,
                effectiveResponder, admission, continuationContext);
        Thread worker = c.startRunWorker(ctx);
        try {
            worker.start();
        } catch (RuntimeException e) {
            c.lifecycle.releaseRun(sessionId, runId, "worker_start_failed");
            throw e;
        }
    }
    void runWorker(ChatRunExecContext ctx) {
        MDC.put("requestId", ctx.requestId);
        MDC.put("chatRunId", ctx.runId);
        c.lifecycle.countRunStarted(ctx.runId);
        if (ctx.effectiveResponder != null && ctx.effectiveResponder.participantId() != null) {
            c.runParticipants.put(ctx.runId, ctx.effectiveResponder.participantId().toString());
        }
        try {
            prepareRun(ctx);
            buildAgentRequest(ctx);
            encodeRequest(ctx);
            dispatchLoop(ctx);
        } catch (CpApiException e) {
            ChatController.logger.warn("[LIFECYCLE] service=cp event=chat_run_failed requestId={} runId={} errorCode={}",
                    ctx.requestId, ctx.runId, e.getCode(), e);
            c.lifecycle.sendRunErrorAndDone(ctx.sessionId, ctx.requestId, ctx.runId, e.getCode(),
                    e.getMessage(), "error", ctx.terminalSent);
            ctx.terminalStatus.set("failed");
            ctx.terminalErrorCode.compareAndSet(null, e.getCode());
        } catch (java.net.http.HttpTimeoutException e) {
            ChatController.logger.warn("[LIFECYCLE] service=cp event=chat_run_failed requestId={} sessionId={} runId={} errorCode=AGENT_TIMEOUT timeoutMs=30000",
                    ctx.requestId, ctx.sessionId, ctx.runId, e);
            c.healthMonitor.getAgentBreaker().recordFailure();
            c.lifecycle.sendRunErrorAndDone(ctx.sessionId, ctx.requestId, ctx.runId, "AGENT_TIMEOUT",
                    "Agent request timed out after 30 seconds", "ambiguous", ctx.terminalSent);
            ctx.terminalStatus.set("failed");
            ctx.terminalErrorCode.compareAndSet(null, "AGENT_TIMEOUT");
        } catch (java.io.IOException e) {
            if (ctx.approvalInFlight.get()) {
                ChatController.logger.warn("[LIFECYCLE] service=cp event=chat_relay_interrupted requestId={} sessionId={} runId={} reason=approval_in_flight outcome=ambiguous",
                        ctx.requestId, ctx.sessionId, ctx.runId);
                c.lifecycle.sendRunErrorAndDone(ctx.sessionId, ctx.requestId, ctx.runId,
                        "AGENT_STREAM_INTERRUPTED", "Connection interrupted while awaiting approval; "
                                + "the pending decision stays recoverable", "ambiguous", ctx.terminalSent);
                ctx.terminalStatus.set("failed");
                ctx.terminalErrorCode.compareAndSet(null, "AGENT_STREAM_INTERRUPTED");
            } else {
                ChatController.logger.error("[LIFECYCLE] service=cp event=chat_run_failed requestId={} sessionId={} runId={} errorCode=CHAT_EXECUTION_FAILED",
                        ctx.requestId, ctx.sessionId, ctx.runId, e);
                c.healthMonitor.getAgentBreaker().recordFailure();
                c.lifecycle.sendRunErrorAndDone(ctx.sessionId, ctx.requestId, ctx.runId,
                        "CHAT_EXECUTION_FAILED", "Chat execution failed", "error", ctx.terminalSent);
                ctx.terminalStatus.set("failed");
                ctx.terminalErrorCode.compareAndSet(null, "CHAT_EXECUTION_FAILED");
            }
        } catch (Exception e) {
            ChatController.logger.error("[LIFECYCLE] service=cp event=chat_run_failed requestId={} sessionId={} runId={} errorCode=CHAT_EXECUTION_FAILED",
                    ctx.requestId, ctx.sessionId, ctx.runId, e);
            c.healthMonitor.getAgentBreaker().recordFailure();
            c.lifecycle.sendRunErrorAndDone(ctx.sessionId, ctx.requestId, ctx.runId,
                    "CHAT_EXECUTION_FAILED", "Chat execution failed", "error", ctx.terminalSent);
            ctx.terminalStatus.set("failed");
            ctx.terminalErrorCode.compareAndSet(null, "CHAT_EXECUTION_FAILED");
        } finally {
            if (c.businessMetrics != null) {
                String status = ctx.terminalStatus.get();
                if (status != null) {
                    c.businessMetrics.runFinished(ctx.runId, ChatRunDiagnostics.metricOutcome(status),
                            ctx.terminalErrorCode.get());
                } else {
                    c.businessMetrics.discard(ctx.runId);
                }
            }
            c.lifecycle.releaseRun(ctx.sessionId, ctx.runId, "run_finished");
            c.runParticipants.remove(ctx.runId);
            MDC.remove("requestId");
            MDC.remove("chatRunId");
        }
    }
    void prepareRun(ChatRunExecContext ctx) throws Exception {
                ctx.persistedRun = c.chatRunReadService.findExecutionRun(ctx.runId)
                        .orElseThrow(() -> new IllegalStateException("Chat run not found"));
                SummaryProvider.RunSummaryConfig summaryConfig = summaryConfig(ctx.persistedRun);
                try {
                    if (ctx.workspaceId != null && ctx.continuationContext == null
                            && c.contextService.shouldAutoCompact(ctx.sessionId, ctx.runId)) {
                        c.contextService.compact(ctx.sessionId, ctx.workspaceId, ctx.userId, null, "auto",
                                ctx.runId, null, summaryConfig);
                        ChatController.logger.info("[LIFECYCLE] service=cp event=chat_pre_run_compaction sessionId={} runId={}", ctx.sessionId, ctx.runId);
                    }
                } catch (Exception gateError) {
                    ChatController.logger.warn("[LIFECYCLE] service=cp event=chat_pre_run_compaction_failed sessionId={} runId={} error={}",
                            ctx.sessionId, ctx.runId, gateError.getMessage());
                }
                ctx.refreshRootAgentsMd = c.diagnostics.shouldRefreshRootAgentsMd(ctx.persistedRun.context());
                if (ctx.workspaceId != null && ctx.continuationContext == null) {
                    try {
                        String sourceStatus = c.contextSourceRefreshService.refreshForRun(
                                ctx.sessionId, ctx.workspaceId, ctx.userId, ctx.refreshRootAgentsMd);
                        ChatController.logger.info("[LIFECYCLE] service=cp event=chat_pre_run_source_refresh sessionId={} runId={} status={}",
                                ctx.sessionId, ctx.runId, sourceStatus);
                        if ("created".equals(sourceStatus) || "updated".equals(sourceStatus)) {
                            c.sseManager.send(ctx.sessionId,
                                    EventKeys.CONTEXT_SOURCES_CHANGED.key(), Map.of(
                                    "type", "context_sources_changed",
                                    "sourceKey", "AGENTS.md",
                                    "status", sourceStatus));
                        }
                    } catch (Exception sourceError) {
                        ChatController.logger.warn("[LIFECYCLE] service=cp event=chat_pre_run_source_refresh_failed sessionId={} runId={} error={}",
                                ctx.sessionId, ctx.runId, sourceError.getMessage());
                        if (ctx.refreshRootAgentsMd) {
                            c.contextSourceRefreshService.markSourceUnavailable(ctx.sessionId, ctx.workspaceId, ctx.userId);
                        }
                    }
                }
                c.lifecycle.transitionRun(ctx.runId, List.of("accepted", "queued"), "running", null, null, null, 0, 0);
                ctx.effectiveProvider = ctx.persistedRun.provider() == null ? ctx.provider : ctx.persistedRun.provider();
                ctx.effectiveModel = ctx.persistedRun.model() == null ? ctx.model : ctx.persistedRun.model();
                ctx.credentialLease = null;
                if (ctx.persistedRun.providerConnectionId() != null) {
                    String leasePrincipalId = ctx.effectiveResponder == null || ctx.effectiveResponder.principalId() == null
                            ? null : ctx.effectiveResponder.principalId().toString();
                    ctx.credentialLease = c.credentialLeases.issue(ctx.userId, ctx.workspaceId, ctx.sessionId, ctx.runId,
                            ctx.persistedRun.providerConnectionId(), ctx.effectiveProvider, ctx.effectiveModel,
                            ctx.persistedRun.connectionRevision(), leasePrincipalId,
                            c.lifecycle.leaseCapFor(ctx.effectiveResponder, ctx.workspaceId, ctx.sessionId),
                            ctx.continuationContext == null ? ctx.admission : null);
                }
    }
    private static SummaryProvider.RunSummaryConfig summaryConfig(
            ChatRunReadService.ExecutionRun run) {
        return new SummaryProvider.RunSummaryConfig(
                run.provider(), run.model(), run.providerConnectionId(), run.connectionRevision(),
                RunConfigPayload.project(run.configSnapshot()));
    }
    void buildAgentRequest(ChatRunExecContext ctx) throws Exception {
                ctx.agentRequest = new java.util.LinkedHashMap<>();
                ctx.agentRequest.put("sessionId", ctx.sessionId);
                ctx.agentRequest.put("content", ctx.content);
                ctx.agentRequest.put("userId", ctx.userId);
                ctx.agentRequest.put("workspaceId", ctx.workspaceId);
                ctx.agentRequest.put("requestId", ctx.requestId);
                ctx.agentRequest.put("runId", ctx.runId);
                c.diagnostics.putParentRunId(ctx.agentRequest, ctx.persistedRun.parentRunId());
                ctx.agentRequest.put("stream", true);
                Map<String, Object> continuation = ChatRunAgentContinuation.build(ctx);
                if (continuation != null) {
                    ctx.agentRequest.put("continuation", continuation);
                }
                if (ctx.effectiveProvider != null && !ctx.effectiveProvider.isBlank()) {
                    ctx.agentRequest.put("provider", ctx.effectiveProvider);
                }
                ctx.agentRequest.put("toolMode", ctx.toolMode == null || ctx.toolMode.isBlank() ? "none" : ctx.toolMode);
                if (ctx.effectiveModel != null && !ctx.effectiveModel.isEmpty()) {
                    ctx.agentRequest.put("model", ctx.effectiveModel);
                }
                if (ctx.credentialLease != null) {
                    ctx.agentRequest.put("credentialLease", ctx.credentialLease.token());
                    ctx.agentRequest.put("providerConnectionId", ctx.persistedRun.providerConnectionId());
                    ctx.agentRequest.put("connectionRevision", ctx.persistedRun.connectionRevision());
                }
                ctx.boundSession = ctx.workspaceId == null
                        ? c.sessionService.requireOwnedSession(ctx.sessionId, ctx.userId)
                        : c.sessionService.requireCurrent(ctx.sessionId, ctx.userId, ctx.workspaceId);
                ctx.agentRequest.put("contextTemplateSnapshot", ctx.persistedRun.context().contextTemplateSnapshot());
                ctx.imageReferences = c.chatRunReadService
                        .findUserMessageAttachmentsJson(ctx.runId)
                        .map(c.chatAttachmentService::imageReferencesFromAttachmentsJson)
                        .orElseGet(List::of);
                if (!ctx.imageReferences.isEmpty()) {
                    ctx.agentRequest.put("images", ctx.imageReferences);
                }
                ctx.ragContext = ChatRunRagContextReader.resolve(
                        c.ragContextService, c.chatRunReadService, ctx.persistedRun.ragContext(),
                        ctx.runId, ctx.userId, ctx.workspaceId, ctx.content,
                        ctx.persistedRun.context().contextTemplateSnapshot());
                ChatRunRagContextReader.apply(ctx.agentRequest, ctx.ragContext);
                ctx.componentSources =
                        c.contextTemplateSourceService.resolve(ctx.persistedRun.context(), ctx.boundSession);
                if (!ctx.componentSources.isEmpty()) {
                    ctx.agentRequest.put("componentSources", ctx.componentSources);
                }
                ctx.agentInstructions = c.agentPrincipalService.resolveSystemInstructionsForRun(
                        ctx.persistedRun.context().agentPrincipalId());
                if (ctx.agentInstructions != null) {
                    ctx.agentRequest.put("instructions", ctx.agentInstructions);
                }
                ctx.runConfig = RunConfigPayload.project(ctx.persistedRun.configSnapshot());
                ctx.agentRequest.put("runConfig", ctx.runConfig);
                if (ctx.workspaceId != null) {
                    ctx.agentRequest.putAll(c.mcpToolTimeoutService.toolTimeoutPayload(ctx.workspaceId, ctx.userId, ctx.toolTimeouts));
                }
                if (!ctx.attachments.isEmpty()) {
                    List<Map<String, Object>> agentAttachments = new ArrayList<>();
                    for (com.cc01cc.p.xihe.cp.files.dto.AttachmentInfo info : ctx.attachments) {
                        Map<String, Object> a = new java.util.LinkedHashMap<>();
                        a.put("fileId", info.getId());
                        a.put("name", info.getName());
                        a.put("type", info.getType());
                        a.put("url", info.getUrl());
                        agentAttachments.add(a);
                    }
                    ctx.agentRequest.put("attachments", agentAttachments);
                }
                if (ctx.workspaceId != null) {
                    c.support.attachPathMentions(ctx.agentRequest, ctx.sessionId, ctx.userId, ctx.workspaceId, ctx.content);
                }
    }
    void encodeRequest(ChatRunExecContext ctx) throws Exception {
                ctx.agentRequestBody = c.objectMapper.writeValueAsString(ctx.agentRequest);
                ctx.runToken = c.agentRunTokens.issue(UUID.fromString(ctx.runId), UUID.fromString(ctx.sessionId),
                        c.diagnostics.uuidOrNull(ctx.workspaceId), c.diagnostics.uuidOrNull(ctx.persistedRun.context().agentPrincipalId()),
                        com.cc01cc.p.xihe.cp.auth.AgentRunTokenService.ISSUER_DISPATCH).token();
                c.lifecycle.recordContextFingerprint(ctx.runId, ctx.sessionId, ctx.userId, ctx.workspaceId, ctx.persistedRun, ctx.content,
                        ctx.componentSources, ctx.agentInstructions, ctx.runConfig, ctx.agentRequest);
                c.eventPublisher.publishEvent(new GuardSurfaceFacts.SurfacesAssembled(
                        ctx.sessionId, ctx.workspaceId, ctx.userId, ctx.runId,
                        ctx.effectiveResponder == null ? null : ctx.effectiveResponder.principalId(),
                        ctx.persistedRun, ctx.content, ctx.toolMode, ctx.componentSources));
                ctx.overflowRetried = false;
                ctx.directApiRequest = ctx.persistedRun.context().contextTemplateSnapshot() != null
                        && ctx.persistedRun.context().contextTemplateSnapshot().path("template").path("bodySource").isTextual();
                ctx.relayResult = null;
    }
    void dispatchLoop(ChatRunExecContext ctx) throws Exception {
                while (true) {
                    HttpRequest.Builder dispatchBuilder = HttpRequest.newBuilder(URI.create(c.agentUrl))
                        .header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                        .header(HttpHeaders.ACCEPT, MediaType.TEXT_EVENT_STREAM_VALUE)
                        .header("Authorization", "Bearer " + c.agentApiToken)
                        .header("X-Request-Id", ctx.requestId)
                        .header("X-Chat-Run-Id", ctx.runId)
                        .header("X-Run-Token", ctx.runToken)
                        .header("X-User-Id", ctx.userId)
                        .header("X-Session-Id", ctx.sessionId);
                    if (ctx.workspaceId != null) {
                        dispatchBuilder.header("X-Workspace-Id", ctx.workspaceId);
                    }
                    if (ctx.overflowRetried) {
                        dispatchBuilder.header("X-Overflow-Retry", "1");
                    }
                    HttpRequest agentRequestMessage = dispatchBuilder
                        .timeout(Duration.ofSeconds(30))
                        .POST(HttpRequest.BodyPublishers.ofString(ctx.agentRequestBody, StandardCharsets.UTF_8))
                        .build();
                    long startMs = System.currentTimeMillis();
                    HttpResponse<InputStream> response = c.agentHttpClient.send(
                        agentRequestMessage,
                        HttpResponse.BodyHandlers.ofInputStream()
                    );
                    long elapsedMs = System.currentTimeMillis() - startMs;
                    if (response.statusCode() >= 400) {
                        String upstreamBody;
                        try (InputStream errorBody = response.body()) {
                            upstreamBody = new String(errorBody.readAllBytes(), StandardCharsets.UTF_8);
                        }
                        Map<?, ?> upstreamProblem = c.diagnostics.asMap(c.diagnostics.parsePayload("error", upstreamBody));
                        String upstreamCode = c.diagnostics.safeErrorCode(c.diagnostics.stringValue(upstreamProblem, "code"));
                        if (!ctx.directApiRequest && "CONTEXT_OVERFLOW".equals(upstreamCode) && !ctx.overflowRetried
                                && c.lifecycle.tryOverflowRecovery(ctx.sessionId, ctx.workspaceId, ctx.userId, ctx.requestId, ctx.runId,
                                        ctx.effectiveModel, ctx.terminalSent, summaryConfig(ctx.persistedRun))) {
                            ctx.overflowRetried = true;
                            continue;
                        }
                        String detail = ChatErrorDetails.safeErrorDetail(upstreamCode);
                        ChatController.logger.error("[LIFECYCLE] service=cp event=chat_run_failed requestId={} sessionId={} runId={} errorCode={} upstreamStatus={} durationMs={}",
                                ctx.requestId, ctx.sessionId, ctx.runId, upstreamCode, response.statusCode(), elapsedMs);
                        c.healthMonitor.getAgentBreaker().recordFailure();
                        c.lifecycle.sendRunErrorAndDone(ctx.sessionId, ctx.requestId, ctx.runId, upstreamCode, detail, "error", ctx.terminalSent);
                        return;
                    }
                    c.healthMonitor.getAgentBreaker().recordSuccess();
                    ChatController.logger.info("[LIFECYCLE] service=cp event=chat_run_forwarded requestId={} sessionId={} runId={} status={} durationMs={}",
                            ctx.requestId, ctx.sessionId, ctx.runId, response.statusCode(), elapsedMs);
                    try (InputStream agentStream = response.body()) {
                        ctx.relayResult = c.stream.relayAgentStream(
                                ctx.sessionId, agentStream, ctx.requestId, ctx.runId, ctx.userId, ctx.workspaceId,
                                ctx.approvalInFlight, !ctx.directApiRequest && !ctx.overflowRetried);
                    }
                    if (!ctx.directApiRequest && "CONTEXT_OVERFLOW".equals(ctx.relayResult.errorCode()) && !ctx.overflowRetried) {
                        ctx.terminalSent.set(false);
                        if (c.lifecycle.tryOverflowRecovery(ctx.sessionId, ctx.workspaceId, ctx.userId, ctx.requestId, ctx.runId,
                                ctx.effectiveModel, ctx.terminalSent, summaryConfig(ctx.persistedRun))) {
                            ctx.overflowRetried = true;
                            continue;
                        }
                        ChatController.logger.error("[LIFECYCLE] service=cp event=chat_run_failed requestId={} sessionId={} runId={} errorCode=CONTEXT_OVERFLOW reason=preflight_failed",
                                ctx.requestId, ctx.sessionId, ctx.runId);
                        c.lifecycle.sendRunErrorAndDone(ctx.sessionId, ctx.requestId, ctx.runId, "CONTEXT_OVERFLOW",
                                ChatErrorDetails.safeErrorDetail("CONTEXT_OVERFLOW"), "error", ctx.terminalSent);
                        return;
                    }
                    break;
                }
                ctx.assistantContent = ctx.relayResult.assistantContent();
                ctx.reasoningContent = ctx.relayResult.reasoningContent();
                ChatController.logger.info("[LIFECYCLE] service=cp event=chat_run_finished requestId={} sessionId={} runId={} assistantChars={} reasoningChars={}",
                        ctx.requestId, ctx.sessionId, ctx.runId, ctx.assistantContent == null ? 0 : ctx.assistantContent.length(),
                        ctx.reasoningContent == null ? 0 : ctx.reasoningContent.length());
                ctx.assistantMessageId = c.chatSubmissionService.persistAssistantResponse(
                        ctx.sessionId, ctx.runId, ctx.assistantContent, ctx.reasoningContent);
                if (ctx.assistantMessageId != null) {
                    ChatController.logger.info("[LIFECYCLE] service=cp event=chat_assistant_persisted requestId={} sessionId={} runId={} messageId={} assistantChars={}",
                            ctx.requestId, ctx.sessionId, ctx.runId, ctx.assistantMessageId,
                            ctx.assistantContent == null ? 0 : ctx.assistantContent.length());
                }
                ctx.outcome = ctx.relayResult.outcome();
                ctx.status = "success".equals(ctx.outcome)
                        ? "succeeded"
                        : "partial".equals(ctx.outcome) ? "partial" : "ambiguous".equals(ctx.outcome) ? "ambiguous" : "failed";
                ctx.exhaustedDimension = "RUN_BUDGET_EXHAUSTED".equals(ctx.relayResult.errorCode())
                        ? ctx.relayResult.budgetDimension() : null;
                ctx.terminalCommitted = c.lifecycle.transitionRun(
                        ctx.runId,
                        List.of("running", "streaming", "awaiting_approval"),
                        ctx.status,
                        ctx.outcome,
                        ctx.relayResult.errorCode(),
                        ctx.exhaustedDimension == null ? null : "budgetDimension=" + ctx.exhaustedDimension,
                        ctx.relayResult.tokenCount(),
                        ctx.assistantContent == null ? 0 : ctx.assistantContent.length(),
                        ctx.relayResult.usageEnvelope(),
                        ctx.exhaustedDimension,
                        ctx.relayResult.agentContextTruncation());
                ctx.terminalStatus.set(ctx.status);
                ctx.terminalErrorCode.set(ctx.relayResult.errorCode());
                ctx.currentRunStatus = c.lifecycle.runStatus(ctx.runId);
                ctx.durableTerminal = ctx.terminalCommitted
                        || (ctx.currentRunStatus != null && ChatRunTerminalService.isTerminalStatus(ctx.currentRunStatus));
                ctx.cancelOwnsTerminal = "cancelling".equals(ctx.currentRunStatus);
                if ((ctx.durableTerminal || ctx.cancelOwnsTerminal)
                        && ctx.terminalSent.compareAndSet(false, true)) {
                    for (ChatRunApproval.RelayedTerminalEvent terminalEvent : ctx.relayResult.terminalEvents()) {
                        c.approval.dispatchRelayedEvent(ctx.sessionId, terminalEvent.name(), terminalEvent.data(),
                                ctx.runId, ctx.requestId, ctx.userId, ctx.workspaceId, ctx.relayResult.runState());
                    }
                } else if (ctx.terminalCommitted) {
                    ChatController.logger.warn("[LIFECYCLE] service=cp event=chat_terminal_sse_suppressed requestId={} runId={} reason=terminal_already_sent",
                            ctx.requestId, ctx.runId);
                } else {
                    ChatController.logger.warn("[LIFECYCLE] service=cp event=chat_terminal_sse_suppressed requestId={} runId={} status={} reason=terminal_owner_unknown",
                            ctx.requestId, ctx.runId, ctx.currentRunStatus);
                }
    }
}
