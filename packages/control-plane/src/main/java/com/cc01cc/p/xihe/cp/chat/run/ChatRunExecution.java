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

/** task-1265: the per-run worker (prepare, payload, dispatch loop) split out of ChatController. */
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
                // PLAN-294 M3 (decisions #4/#18): pre-run compaction gate — the gate
                // compresses history before the run consumes it. Context service owns the
                // cooldown/anti-thrash rules. PLAN-0645 removed the implicit "one run per
                // Session" serialization this comment used to rely on: two runs of the same
                // Session can both pass the gate, and per-Session compaction mutual exclusion
                // is a PLAN-0645 backlog item, not an invariant.
                try {
                    // PLAN-0410 T2.2: the gate resolves THIS Run's branch path —
                    // sibling Run usage/summary/circuit never drive the decision.
                    if (ctx.workspaceId != null && ctx.continuationContext == null
                            && c.contextService.shouldAutoCompact(ctx.sessionId, ctx.runId)) {
                        // Auto-compaction is a workspace-context feature; pure chat has no workspace projection.
                        c.contextService.compact(ctx.sessionId, ctx.workspaceId, ctx.userId, null, "auto",
                                ctx.runId, null, summaryConfig);
                        ChatController.logger.info("[LIFECYCLE] service=cp event=chat_pre_run_compaction sessionId={} runId={}", ctx.sessionId, ctx.runId);
                    }
                } catch (Exception gateError) {
                    // The gate never blocks a run: failed compaction degrades
                    // to no compaction and the overflow fallback (runner)
                    // remains the safety net.
                    ChatController.logger.warn("[LIFECYCLE] service=cp event=chat_pre_run_compaction_failed sessionId={} runId={} error={}",
                            ctx.sessionId, ctx.runId, gateError.getMessage());
                }
                ctx.refreshRootAgentsMd = c.diagnostics.shouldRefreshRootAgentsMd(ctx.persistedRun.context());
                // PLAN-0340/0415: the source policy is fixed by the admission
                // template. per_chat_run refreshes each turn; per_session pins
                // the first successful source snapshot for this Session.
                if (ctx.workspaceId != null && ctx.continuationContext == null) {
                    // Pure chat has no workspace file/context sources; the whole refresh chain is
                    // workspace-scoped (ContextTemplateSourceService resolves workspace roots).
                    try {
                        String sourceStatus = c.contextSourceRefreshService.refreshForRun(
                                ctx.sessionId, ctx.workspaceId, ctx.userId, ctx.refreshRootAgentsMd);
                        ChatController.logger.info("[LIFECYCLE] service=cp event=chat_pre_run_source_refresh sessionId={} runId={} status={}",
                                ctx.sessionId, ctx.runId, sourceStatus);
                        // PLAN-0340 U2: only AGENTS.md chain created/updated (not env, not unchanged/failed).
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
                        // Env refresh can fail while per_session L1 is deliberately
                        // frozen; only mark L1 unavailable when this Run attempted it.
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
                    // PLAN-0689 A7/D-55: the lease identity is the ONE Responder resolved at dispatch
                    // entry (request thread or durable-run handoff) — the same principal that bounds
                    // the cap. A missing Responder is refused by leaseCapFor below; never fall back
                    // to the dropped Session column.
                    String leasePrincipalId = ctx.effectiveResponder == null || ctx.effectiveResponder.principalId() == null
                            ? null : ctx.effectiveResponder.principalId().toString();
                    ctx.credentialLease = c.credentialLeases.issue(ctx.userId, ctx.workspaceId, ctx.sessionId, ctx.runId,
                            ctx.persistedRun.providerConnectionId(), ctx.effectiveProvider, ctx.effectiveModel,
                            ctx.persistedRun.connectionRevision(), leasePrincipalId,
                            // PLAN-0623 M1b-② / PLAN-0689 A7/D-55: single-source cap — the same
                            // Responder that names the lease identity also bounds it.
                            c.lifecycle.leaseCapFor(ctx.effectiveResponder, ctx.workspaceId, ctx.sessionId),
                            ctx.continuationContext == null ? ctx.admission : null);
                }
    }

    /**
     * task-2093: project the Run's admission-frozen config once for the pre-run
     * summary hop. The projection never re-reads a config layer; it is the same
     * document dispatch sends to the Agent.
     */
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
                // PLAN-0660 T5.16 + task-1880: the parent pointer still tells the Agent it is a
                // child (wake framing, lineage), but it no longer gates ask_user — CP admits an
                // ask from any run whose Session has a human interaction surface.
                c.diagnostics.putParentRunId(ctx.agentRequest, ctx.persistedRun.parentRunId());
                ctx.agentRequest.put("stream", true);
                if (ctx.continuationContext != null) {
                    if (!ctx.continuationContext.checkpoint().equals(ctx.persistedRun.continuation())) {
                        throw new IllegalStateException("Continuation dispatch event does not match ChatRun provenance");
                    }
                    Map<String, Object> continuation = new java.util.LinkedHashMap<>();
                    continuation.put("mode", ctx.continuationContext.checkpoint().mode());
                    continuation.put("sourceRunId", ctx.continuationContext.checkpoint().sourceRunId());
                    continuation.put("continuationRunId", ctx.runId);
                    continuation.put("lineageId", ctx.continuationContext.checkpoint().lineageId());
                    continuation.put("threadId", ctx.continuationContext.checkpoint().threadId());
                    continuation.put("checkpointId", ctx.continuationContext.checkpoint().checkpointId());
                    continuation.put("eventSequence", ctx.continuationContext.checkpoint().eventSequence());
                    continuation.put("branchId", ctx.continuationContext.checkpoint().branchId());
                    continuation.put("completedToolCallIds", ctx.continuationContext.completedToolCallIds());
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
                // PLAN-0415 M1: only the admission-frozen template snapshot and,
                // when present, the CP-selected model instructions cross to Agent.
                // The existing AgentChatIntegrationTest security contract keeps
                // principal IDs and permission snapshots strictly CP-local.
                ctx.boundSession = ctx.workspaceId == null
                        ? c.sessionService.requireOwnedSession(ctx.sessionId, ctx.userId)
                        : c.sessionService.requireCurrent(ctx.sessionId, ctx.userId, ctx.workspaceId);
                // PLAN-0689 A4 (T1.4 / design §2): the run's own stamp is the only execution
                // identity. A Session with no binding is legal (dev data / HUMAN-only sessions)
                // and must not fail the dispatch here.
                ctx.agentRequest.put("contextTemplateSnapshot", ctx.persistedRun.context().contextTemplateSnapshot());
                // PLAN-0605: image references (ids + metadata only). Bytes stay behind the
                // run-bound internal route; the Agent pulls them lazily while rendering.
                ctx.imageReferences = c.chatRunReadService
                        .findUserMessageAttachmentsJson(ctx.runId)
                        .map(c.chatAttachmentService::imageReferencesFromAttachmentsJson)
                        .orElseGet(List::of);
                if (!ctx.imageReferences.isEmpty()) {
                    ctx.agentRequest.put("images", ctx.imageReferences);
                }
                // task-1731: retrieve once, freeze on the Run, then reuse the frozen document.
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
                // PLAN-0689 A4 (T1.4 / design §3-A): instructions for THIS run resolve from the
                // run's own principal stamp, not from the Session column A7 deletes.
                ctx.agentInstructions = c.agentPrincipalService.resolveSystemInstructionsForRun(
                        ctx.persistedRun.context().agentPrincipalId());
                if (ctx.agentInstructions != null) {
                    ctx.agentRequest.put("instructions", ctx.agentInstructions);
                }
                // task-1860: this Run's admission-frozen Session document is the ONE configuration
                // fact source. The projection below is a shape adapter only; it never re-reads
                // config layers, so a later workspace/user edit cannot change an in-flight Run.
                ctx.runConfig = RunConfigPayload.project(ctx.persistedRun.configSnapshot());
                ctx.agentRequest.put("runConfig", ctx.runConfig);
                // PLAN-0308 M1（spec S2.1）：CP 计算好的等待值随 run 下发（Agent 只消费）；
                // per-call 原始值（T1.9）同批下发，供 Agent 随工具调用附带入站头。
                // Pure chat has no MCP tool face; the timeout payload is workspace-scoped (cache key
                // is the workspace id) and is therefore omitted rather than resolved with null.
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
                // PLAN-0635 M2: additive, optional — absent when the message mentions no path.
                if (ctx.workspaceId != null) {
                    c.support.attachPathMentions(ctx.agentRequest, ctx.sessionId, ctx.userId, ctx.workspaceId, ctx.content);
                }

    }

    void encodeRequest(ChatRunExecContext ctx) throws Exception {
                ctx.agentRequestBody = c.objectMapper.writeValueAsString(ctx.agentRequest);

                // task-1231: the credential the Agent uses to call BACK into CP. Minted once per dispatch
                // (the overflow retry below re-sends the same token); revoked in the terminal transaction.
                ctx.runToken = c.agentRunTokens.issue(UUID.fromString(ctx.runId), UUID.fromString(ctx.sessionId),
                        c.diagnostics.uuidOrNull(ctx.workspaceId), c.diagnostics.uuidOrNull(ctx.persistedRun.context().agentPrincipalId()),
                        com.cc01cc.p.xihe.cp.auth.AgentRunTokenService.ISSUER_DISPATCH).token();

                // PLAN-0666 M1b: fingerprint the outbound context at the first dispatch.
                // Placed after the payload is complete and before any POST — the only point where
                // every layer (componentSources/instructions/overrides/images) exists (design D3).
                // Fail-open: never blocks the run.
                c.lifecycle.recordContextFingerprint(ctx.runId, ctx.sessionId, ctx.userId, ctx.workspaceId, ctx.persistedRun, ctx.content,
                        ctx.componentSources, ctx.agentInstructions, ctx.runConfig, ctx.agentRequest);
                // task-1912: the assembled surfaces are facts the run decides here, before the first
                // provider POST. Publishing them is gated on an enabled advice subscription, and a
                // publish failure never blocks the run (advice input, not an execution gate).
                c.eventPublisher.publishEvent(new GuardSurfaceFacts.SurfacesAssembled(
                        ctx.sessionId, ctx.workspaceId, ctx.userId, ctx.runId,
                        ctx.effectiveResponder == null ? null : ctx.effectiveResponder.principalId(),
                        ctx.persistedRun, ctx.content, ctx.toolMode, ctx.componentSources));

                // PLAN-0341 T1.1 (decision #2/#3): at-most-once overflow retry.
                // On CONTEXT_OVERFLOW: force-compact (bypass cooldown) → preflight →
                // re-dispatch the same runId before any terminal transition.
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
                        // PLAN-0647: the header is omitted (not null) for a workspace-less Run.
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

                // PLAN-0572 D5: persist a tool-only terminal turn as well; the
                // service returns null only when there is neither text nor tools nor reasoning.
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
                // PLAN-0492 T2.2: a budget-exhausted run converges to `failed`
                // (via the relay outcome) with the exhausted dimension written as
                // the durable terminal fact (history payload + error detail).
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
                // PLAN-0352 V1: the session SSE must observe the terminal error/done
                // BEFORE the connection closes. Two real orders exist around session
                // delete (claim `cancelling` → settleCancellation durable `cancelled`):
                // ① settle already committed → our transition is a no-op but the events
                //    must still be delivered; ② relay ends first while the run sits in
                //    `cancelling` → the durable terminal is owned by the settle path,
                //    and our job is only client delivery. The terminalSent CAS keeps
                //    delivery emit-once in both orders.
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
