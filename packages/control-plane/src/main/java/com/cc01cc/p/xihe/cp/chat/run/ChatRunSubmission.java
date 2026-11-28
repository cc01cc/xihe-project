package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.entity.ChatRun;
import com.cc01cc.p.xihe.cp.entity.Message;
import com.cc01cc.p.xihe.cp.entity.Session;
import com.cc01cc.p.xihe.cp.entity.SessionParticipant;
import com.cc01cc.p.xihe.cp.files.dto.AttachmentInfo;
import com.cc01cc.p.xihe.cp.provider.ProviderCredentialLeaseService;
import com.cc01cc.p.xihe.cp.service.SessionParticipantService;
import com.cc01cc.p.xihe.cp.status.HealthMonitor;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Set;
import org.springframework.http.ResponseEntity;
import com.cc01cc.p.xihe.cp.config.TenantContext;
import com.cc01cc.p.xihe.cp.config.ProblemDetailsHandler;
import org.springframework.http.HttpStatus;
import com.cc01cc.p.xihe.cp.status.CircuitBreaker;
import org.springframework.http.MediaType;

/** task-1265: per-request state + validation phases for {@code POST /api/v1/chat}. */
final class ChatRunSubmission {
    private static final org.slf4j.Logger logger =
            org.slf4j.LoggerFactory.getLogger(ChatRunSubmission.class);
    final ChatController c;
    final Map<String, Object> request;
    final String idempotencyHeader;
    final String workspaceHeader;

    String userId;
    String workspaceId;
    String sessionId;
    String branchId;
    String content;
    String asParticipantId;
    List<UUID> ccParticipantIds;
    List<UUID> toParticipantIds;
    boolean explicitNoResponder;
    String provider;
    String model;
    String toolMode;
    com.cc01cc.p.xihe.cp.timeout.ToolTimeoutPolicy.PerCallMap perCallTimeouts;
    Session workspacelessSession;
    String idempotencyKey;
    SessionParticipant toRunOwner;
    SessionParticipantService.Responder responder;
    List<SessionParticipantService.Responder> responders;
    boolean messageOnly;
    String requestId;
    String runId;
    boolean transportOnlyFailure;
    Session session;
    List<String> attachmentIds;
    List<AttachmentInfo> attachmentInfos;
    String attachmentsJson;
    String requestHash;
    ProviderCredentialLeaseService.Admission admission;
    com.cc01cc.p.xihe.cp.policy.ResourceGovernor.RunAdmission runAdmission;
    List<com.cc01cc.p.xihe.cp.policy.ResourceGovernor.Lease> admittedLeases;
    boolean explicitAsParticipant;
    boolean handedOff;
    ChatRun chatRun;
    Message userMessage;
    /** DEV-017 §4: the binding captured when the Session row was read for this submission. */
    boolean boundAtSubmissionAdmission;
    String frozenProvider;
    String frozenModel;
    String frozenConnectionId;
    Long frozenConnectionRevision;

    ChatRunSubmission(ChatController c, String idempotencyHeader, String workspaceHeader,
                      Map<String, Object> request) {
        this.c = c;
        this.idempotencyHeader = idempotencyHeader;
        this.workspaceHeader = workspaceHeader;
        this.request = request;
    }

    ResponseEntity<Map<String, Object>> handle() {
        ChatRunSubmissionFlow flow = new ChatRunSubmissionFlow(this);
        ResponseEntity<Map<String, Object>> early = parseShape();
        if (early != null) {
            return early;
        }
        early = authorizeWorkspace();
        if (early != null) {
            return early;
        }
        early = flow.authorizeAs();
        if (early != null) {
            return early;
        }
        early = flow.authorizeTargets();
        if (early != null) {
            return early;
        }
        early = prepare();
        if (early != null) {
            return early;
        }
        early = flow.acquire();
        if (early != null) {
            return early;
        }
        try {
            early = flow.submit();
            if (early != null) {
                return early;
            }
            return flow.dispatch();
        } finally {
            if (!handedOff) {
                c.governor.releaseRun(runId);
                c.lifecycle.releaseRun(sessionId, runId, "chat_handoff_failed");
            }
        }
    }

    private ResponseEntity<Map<String, Object>> parseCc() {
        Object rawCc = request.get("cc");
        ccParticipantIds = null;
        if (rawCc == null) {
            return null;
        }
        if (!(rawCc instanceof List<?> ccList)) {
            return ProblemDetailsHandler.problemResponse(HttpStatus.BAD_REQUEST,
                    "INVALID_REQUEST", "cc must be an array of participant UUID strings");
        }
        List<UUID> parsedCc = new ArrayList<>();
        Set<String> seenCc = new HashSet<>();
        for (Object item : ccList) {
            if (!(item instanceof String ccValue) || ccValue.isBlank()) {
                return ProblemDetailsHandler.problemResponse(HttpStatus.BAD_REQUEST,
                        "INVALID_REQUEST", "cc entries must be participant UUID strings");
            }
            try {
                UUID ccId = UUID.fromString(ccValue.trim());
                if (seenCc.add(ccId.toString())) {
                    parsedCc.add(ccId);
                }
            } catch (IllegalArgumentException invalidCc) {
                return ProblemDetailsHandler.problemResponse(HttpStatus.BAD_REQUEST,
                        "INVALID_REQUEST", "cc entries must be participant UUID strings");
            }
        }
        ccParticipantIds = parsedCc;
        return null;
    }

    ResponseEntity<Map<String, Object>> parseShape() {
        userId = TenantContext.getUserId();
        workspaceId = TenantContext.getWorkspaceId();
        if (userId == null) {
            return ProblemDetailsHandler.workspaceContextRequired();
        }
        sessionId = (String) request.get("sessionId");
        if (sessionId == null || sessionId.isBlank()) {
            return ProblemDetailsHandler.problemResponse(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "sessionId is required");
        }
        Object rawBranchId = request.get("branchId");
        if (!(rawBranchId instanceof String branchValue) || branchValue.isBlank()) {
            return ProblemDetailsHandler.problemResponse(
                    HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "branchId is required");
        }

        try {
            branchId = UUID.fromString(branchValue).toString();
        } catch (IllegalArgumentException invalidBranchId) {
            return ProblemDetailsHandler.problemResponse(
                    HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "branchId must be a UUID");
        }
        content = (String) request.getOrDefault("content", "");
        // PLAN-0689 A2 (T1.2 / design §3 B3) retired the ENTRY, not this field: `asParticipantId` is
        // deprecated-NOT-removed and still live below — it is read at the next line, cross-checked
        // against toParticipantIds[0] (the 400 further down), kept as the explicit-attribution branch
        // after the TO authorization, and passed into create(), where responderFor() lets it win over
        // the PRIMARY. What A2 actually removed is the composer control and the caller-supplied
        // `agentPrincipalId` field; old clients that still send this one are served, not rejected (the body is
        // a Map, so nothing 400s on an unknown key) — BL-444 tracks the window. Do not read this
        // comment as "the value is ignored": ChatSubmissionService:207-211 is the authority.
        Object rawAsParticipantId = request.get("asParticipantId");
        if (rawAsParticipantId != null && !(rawAsParticipantId instanceof String)) {
            return ProblemDetailsHandler.problemResponse(HttpStatus.BAD_REQUEST,
                    "INVALID_REQUEST", "asParticipantId must be a UUID string");
        }
        asParticipantId = (String) rawAsParticipantId;
        // PLAN-0630 M5b (D30-14): optional composer cc list — observer participant ids. Every
        // entry must be a UUID string (400 INVALID_REQUEST otherwise); roster membership and
        // disabled state are resolved fail-closed in WakeFanOutService, same as mentions.
        // cc is notify-only and deliberately NOT part of the idempotency request hash.
        ResponseEntity<Map<String, Object>> ccFailure = parseCc();
        if (ccFailure != null) {
            return ccFailure;
        }
        // PLAN-0665 M1 (D6/Q3): explicit TO target set. Shape is validated here (fail-closed
        // 400 INVALID_REQUEST; never silently dropped); roster authz runs with the other participant
        // gates further down (task-65: DELIVERY permission for both kinds, not speak-as — a HUMAN
        // target is notified, an AGENT target answers). Empty/absent ⇒ today's single-TO path.

        // task-443 (F-12 / D-1273): an explicit empty array means "notify nobody" (suppress the
        // primary); an absent field keeps the legacy single-responder path. parse() collapses both,
        // so capture the presence distinction here before it is lost.
        explicitNoResponder = ChatToTargets.isExplicitEmptySelection(request.get(ChatToTargets.FIELD));
        try {
            toParticipantIds = ChatToTargets.parse(request.get(ChatToTargets.FIELD));
        } catch (com.cc01cc.p.xihe.cp.config.CpApiException e) {
            return ProblemDetailsHandler.problemResponse(e.getStatus(), e.getCode(), e.getMessage());
        }
        if (!toParticipantIds.isEmpty()) {
            // PLAN-0665 M1/Q1: asParticipantId may not contradict the explicit selection.
            // task-87: the Run owner is NOT derived here any more — deciding who can ANSWER needs the
            // roster (a HUMAN target never answers), so the derivation moved below the TO
            // authorization. Deriving it from TO[0] unconditionally made the same target set answer
            // 403 or 202 depending on which position the human happened to sit in.
            String firstTarget = toParticipantIds.get(0).toString();
            if (asParticipantId != null && !asParticipantId.isBlank()
                    && !asParticipantId.equalsIgnoreCase(firstTarget)) {
                return ProblemDetailsHandler.problemResponse(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                        "asParticipantId conflicts with toParticipantIds[0]");
            }
        }
        provider = (String) request.get("provider");
        model = (String) request.get("model");
        toolMode = (String) request.getOrDefault("toolMode", "none");
        // PLAN-0308 M1 T1.9（决策 #28/#29，spec S2.2 规则 6）：run 请求可携带 per-tool 超时
        // （per-call，最高优先输入）。非法/超上限 → 400 拒绝并署名，不静默截断。
        perCallTimeouts = 
                c.toolTimeoutPolicy.validatePerCallMap(request.get("toolTimeouts"));
        if (!perCallTimeouts.valid()) {
            return ProblemDetailsHandler.problemResponse(
                    HttpStatus.BAD_REQUEST, "INVALID_REQUEST", perCallTimeouts.error());
        }

        // PLAN-0647 D-678/D-697: the pure-chat (workspace-less) door. The decision uses the ROW
        // (D-47-05), never the interceptor fallback: a workspace Session without a workspace context
        // is a 400; a workspace-less Session needs no workspace. Every surface that requires a
        // workspace is refused here BEFORE any run is persisted: tools (toolMode != none),
        // attachments, TO/CC fan-out and participant views — explicit 400s, zero run rows.
        workspacelessSession = null;
        if (workspaceHeader == null) {
            Session rowProbe;
            try {
                rowProbe = c.sessionService.requireOwnedSession(sessionId, userId);
            } catch (CpApiException e) {
                return ProblemDetailsHandler.problemResponse(e.getStatus(), e.getCode(), e.getMessage());
            }
            if (rowProbe.getWorkspaceId() == null) {
                workspacelessSession = rowProbe;
                // The token/tenant fallback must not leak into a workspace-less run.
                workspaceId = null;
            } else if (workspaceId == null) {
                return ProblemDetailsHandler.problemResponse(HttpStatus.BAD_REQUEST,
                        "WORKSPACE_CONTEXT_REQUIRED",
                        "This Session belongs to a workspace; send X-Workspace-Id");
            }
        }
        if (workspacelessSession != null) {
            if (toolMode != null && !"none".equals(toolMode)) {
                return ProblemDetailsHandler.problemResponse(HttpStatus.BAD_REQUEST,
                        "WORKSPACE_LESS_TOOL_MODE_FORBIDDEN",
                        "A workspace-less Session only supports toolMode=none");
            }
            // D-1438 (task-48): participants are not tools. An independent session is isomorphic to
            // a normal one — several members, humans included, targetable (TO) and cc-able — so those
            // three no longer belong to this gate; "no tool-calling ability" remains the only
            // difference (toolMode above is unchanged). Attachments keep their refusal: files are
            // still workspace-scoped on the service path (ChatAttachmentService), a separate card.
            if (!c.support.extractAttachmentIds(request).isEmpty()) {
                return ProblemDetailsHandler.problemResponse(HttpStatus.BAD_REQUEST,
                        "WORKSPACE_LESS_FEATURE_FORBIDDEN",
                        "A workspace-less Session does not support attachments");
            }
        }
        idempotencyKey = idempotencyHeader == null || idempotencyHeader.isBlank()
                ? UUID.randomUUID().toString()
                : idempotencyHeader.trim();
        if (idempotencyKey.length() > 128) {
            return ProblemDetailsHandler.problemResponse(
                    HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "Idempotency-Key exceeds 128 characters");
        }

        return null;
    }

    ResponseEntity<Map<String, Object>> authorizeWorkspace() {
        if (workspaceId != null && workspacelessSession == null) {
            try {
                c.sessionService.requireWorkspace(userId, workspaceId);
                // PLAN-0618 M1 (BL-178): the frozen docker backend is refused here — before the SSE and
                // circuit-breaker checks — so the client sees the contract's 503 BACKEND_DISABLED instead
                // of a raw Runtime transport error.
                c.sessionService.requireBackendUsableWorkspace(workspaceId);
            } catch (com.cc01cc.p.xihe.cp.config.CpApiException e) {
                return ProblemDetailsHandler.problemResponse(e.getStatus(), e.getCode(), e.getMessage());
            }
        }

        return null;
    }

    ResponseEntity<Map<String, Object>> prepare() {
        // task-1512/task-1528: a session with no agent recipient cannot be answered. Refuse it
        // before admissionSnapshot/ChatModelResolutionService so an agent-less session is never
        // reported as a binding failure (API_TYPE_REBIND_REQUIRED); that code stays reserved for
        // real binding drift. Agents without an eligible responder keep the task-1365 message-only path.
        if (!c.support.hasAgentRecipient(userId, workspaceId, sessionId)) {
            return ProblemDetailsHandler.problemResponse(HttpStatus.BAD_REQUEST, "NO_RECIPIENT",
                    "This session has no agent recipient; add an agent before sending");
        }
        // task-1365: 默认 TO 可多选。显式 as 仍只解析那一个；没有 as 时按 respond_policy 求值。
        responders = c.support.respondersFor(userId, workspaceId, sessionId, content, asParticipantId);
        responder = responders.isEmpty() ? null : responders.get(0);
        // 没有 TO、没有显式「谁都不答」、也解析不出任何回答者 ⇒ 这条消息只落库，不建 run。
        // 显式 TO=[] 保留 D-1273 语义（仍旧建 run 并终结为 suppressed_no_responder）。
        messageOnly = responders.isEmpty() && toParticipantIds.isEmpty() && !explicitNoResponder;
        requestId = c.diagnostics.currentRequestId();
        runId = UUID.randomUUID().toString();
        if (!messageOnly && !c.sseManager.hasEmitter(sessionId)) {
            ChatController.logger.warn("[LIFECYCLE] service=cp event=chat_sse_rejected requestId={} sessionId={} runId={} errorCode=SSE_SUBSCRIPTION_REQUIRED",
                    requestId, sessionId, runId);
            c.lifecycle.countRunRejected(runId, "SSE_SUBSCRIPTION_REQUIRED");
            return ProblemDetailsHandler.problemResponse(HttpStatus.CONFLICT, "SSE_SUBSCRIPTION_REQUIRED", "An active SSE subscription is required");
        }

        // Circuit breaker check
        CircuitBreaker agentBreaker = messageOnly ? null : c.healthMonitor.getAgentBreaker();
        if (!messageOnly && !agentBreaker.allowRequest()) {
            ChatController.logger.warn("[LIFECYCLE] service=cp event=chat_run_rejected requestId={} sessionId={} runId={} errorCode=AGENT_CIRCUIT_OPEN",
                    requestId, sessionId, runId);
            c.lifecycle.countRunRejected(runId, "AGENT_CIRCUIT_OPEN");
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .header("Retry-After", "30")
                .contentType(MediaType.parseMediaType("application/problem+json"))
                .header("X-Request-Id", requestId)
                .body(Map.of(
                    "type", "https://xihe.dev/problems/agent-circuit-open",
                    "title", "Agent service temporarily unavailable",
                    "status", 503,
                    "code", "AGENT_CIRCUIT_OPEN",
                    "detail", "Agent service is temporarily unavailable, retry after 30 seconds",
                    "requestId", requestId
                ));
        }

        // LLM readiness is separate from HTTP liveness. Do not let an
        // unknown/non-ready Agent enter the async or transport queue path.
        // 只落消息的发送不触发任何 Agent 调用，健康/就绪检查对它没有意义。
        if (!messageOnly) {
            HealthMonitor.ServiceHealth agentHealth = c.healthMonitor.getAgentHealth();
            transportOnlyFailure = "down".equals(agentHealth.status())
                    && "ready".equals(agentHealth.llmReady());
            if (!transportOnlyFailure && !c.healthMonitor.isAgentLlmReady()) {
                return c.diagnostics.llmNotReadyResponse(requestId, runId, c.healthMonitor.getAgentLlmReady(),
                        userId, workspaceId);
            }
        }


        try {
            // D-47-05: the ROW decides. A workspace-less Session uses the row probe (the request may
            // still carry a token/header workspace claim — it must not be adopted); a workspace
            // Session keeps the byte-identical requireCurrent path.
            session = workspacelessSession != null
                    ? workspacelessSession
                    : c.sessionService.requireCurrent(sessionId, userId, workspaceId);
        } catch (com.cc01cc.p.xihe.cp.config.CpApiException e) {
            return ProblemDetailsHandler.problemResponse(e.getStatus(), e.getCode(), e.getMessage());
        }
        // From here on, the effective tenant is the ROW's workspace (null for pure chat): lease
        // cap（D-697 []）、Agent payload、wake/mention、run.workspace_id all follow this value.
        workspaceId = session.getWorkspaceId();
        if (session.getDeleteRequestedAt() != null) {
            return ProblemDetailsHandler.problemResponse(
                    HttpStatus.CONFLICT, "SESSION_DELETING", "Session deletion is in progress");
        }
        // DEV-017 §4 (task-1521 requirement 4): the freeze is the authority, not the live Session.
        // A Session that was bound when this submission started keeps that binding for this Run even
        // if the Session row is re-pointed a moment later; the browser's display hints never win.
        // Admission (ChatModelResolutionService / admissionSnapshot) already validated the explicit
        // binding and answers API_TYPE_REBIND_REQUIRED from the frozen fingerprint, so reading the
        // live columns here would be a second, weaker decision path.
        boundAtSubmissionAdmission =
                com.cc01cc.p.xihe.cp.service.ApiRequestTemplateService.isModelBindingComplete(session);
        if (boundAtSubmissionAdmission) {
            frozenProvider = session.getModelProvider();
            frozenModel = session.getModelName();
            frozenConnectionId = session.getProviderConnectionId();
            frozenConnectionRevision = session.getConnectionRevision();
            provider = frozenProvider;
            model = frozenModel;
        }

        attachmentIds = c.support.extractAttachmentIds(request);

        try {
            attachmentInfos = attachmentIds.isEmpty()
                    ? List.of()
                    : c.chatAttachmentService.resolveForChatSubmission(
                            attachmentIds, sessionId, workspaceId, userId, session.getUserId());
        } catch (CpApiException e) {
            return ProblemDetailsHandler.problemResponse(e.getStatus(), e.getCode(), e.getMessage());
        }

        attachmentsJson = null;
        if (!attachmentInfos.isEmpty()) {
            try {
                List<Map<String, Object>> refs = new ArrayList<>();
                for (AttachmentInfo info : attachmentInfos) {
                    Map<String, Object> ref = new java.util.LinkedHashMap<>();
                    ref.put("fileId", info.getId());
                    ref.put("name", info.getName());
                    ref.put("type", info.getType());
                    ref.put("size", info.getSize());
                    refs.add(ref);
                }
                attachmentsJson = c.objectMapper.writeValueAsString(refs);
            } catch (Exception e) {
                ChatController.logger.error("Failed to serialize attachments session={}", sessionId, e);
                return ProblemDetailsHandler.problemResponse(HttpStatus.INTERNAL_SERVER_ERROR, "SERIALIZATION_FAILED", "Attachment serialization failed");
            }
        }

        // 0689 B3: wire field deleted ⇒ the run principal is never part of the identity; the key
        // can no longer appear in the canonical form, so this hash family is "identity v3".
        requestHash = c.support.requestHash(content, provider, model, toolMode, attachmentIds,
                perCallTimeouts.values(), null, branchId,
                ChatToTargets.canonical(toParticipantIds), asParticipantId);
        try {
            var replay = c.chatSubmissionService.findSubmissionReplay(
                    userId, sessionId, idempotencyKey, requestHash);
            if (replay.isPresent()) {
                return ResponseEntity.accepted().body(c.support.runResponse(replay.orElseThrow()));
            }
        } catch (CpApiException e) {
            return ProblemDetailsHandler.problemResponse(e.getStatus(), e.getCode(), e.getMessage());
        }

        if (messageOnly) {
            return prepareMessageOnly();
        }

        // PLAN-0622 D28 (verify V7 / D14): borrow this run's governor slots on the **request
        // thread**, before anything is persisted, so an over-limit POST /chat answers
        // 429 RESOURCE_EXHAUSTED (Retry-After + resourceKind + scope) instead of 202 followed by
        // an asynchronous RESOURCE_EXHAUSTED run failure (R2: a refusal leaves no row behind).
        admission = c.credentialLeases.admit(
                session.getProviderConnectionId(), provider, model, null);
        // task-1200 / task-1239: admission judges TWO layers, fixed order — workspace (provider streams
        // this tenant drives), then principal (runs this subject drives). A refusal from either is the
        // governor's 429 whose scope names the layer, and the governor frees its own workspace lease when
        // the principal layer refuses, so no half lease survives (R2). Borrowed after the credential lease.

        try {
            runAdmission = c.governor.acquireRun(workspaceId, com.cc01cc.p.xihe.cp.policy.ResourceKey.principalRef(
                    responder == null ? null : responder.principalKind(), responder == null ? null : responder.principalId(), userId));
        } catch (RuntimeException refused) {
            if (!admission.isEmpty()) {
                admission.leases().forEach(c.governor::release);
            }
            throw refused;
        }
        admittedLeases = 
                new ArrayList<>(admission.leases());
        admittedLeases.addAll(runAdmission.leases());
        c.governor.bindToRun(runId, admittedLeases);
        return null;
    }

    /**
     * task-1365：没有 TO 的发送 —— 只把用户消息落库，返回 202，不建 {@code chat_runs} 行。
     *
     * <p>落点在建 run 之前：runId 本应同时被 SSE、消息关联与 governor 租约使用，所以这里既不
     * acquire governor，也不要求 SSE 订阅；消息通过 {@code SubmissionTrace.persistUserMessage}
     * 单独提交（与失败重试复用同一条路径），{@code run_id} 保持 NULL。</p>
     */
    private ResponseEntity<Map<String, Object>> prepareMessageOnly() {
        Message only = c.chatSubmissionService.createMessageOnly(
                sessionId, userId, workspaceId, branchId, idempotencyKey, requestHash,
                content, attachmentsJson, attachmentIds,
                ChatDeliveryPayload.toJson(c.objectMapper, toParticipantIds, asParticipantId,
                        ccParticipantIds));
        userMessage = only;
        handedOff = true;
        Map<String, Object> body = new java.util.LinkedHashMap<>();
        body.put("status", "message_only");
        body.put("origin", ChatRun.ORIGIN_USER_SUBMISSION);
        body.put("sessionId", sessionId);
        body.put("messageId", only.getId());
        body.put("runId", null);
        body.put("agentPrincipalId", null);
        ChatController.logger.info("[LIFECYCLE] service=cp event=chat_message_only requestId={} "
                        + "sessionId={} messageId={} cause=no_responder",
                requestId, sessionId, only.getId());
        return ResponseEntity.accepted().body(body);
    }
}
