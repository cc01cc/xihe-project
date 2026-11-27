package com.cc01cc.p.xihe.cp.chat;

import jakarta.persistence.EntityManager;
import com.cc01cc.p.xihe.cp.entity.ChatRun;
import com.cc01cc.p.xihe.cp.entity.McpInvocation;
import com.cc01cc.p.xihe.cp.entity.Message;
import com.cc01cc.p.xihe.cp.entity.MessageRole;
import com.cc01cc.p.xihe.cp.entity.Session;
import com.cc01cc.p.xihe.cp.entity.SessionParticipant;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.DbLockTimeout;
import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.context.service.EventStoreService;
import com.cc01cc.p.xihe.cp.mcp.McpInvocationService;
import com.cc01cc.p.xihe.cp.mcp.PreviewLimits;
import com.cc01cc.p.xihe.cp.policy.GrantPrincipalPathResolver;
import com.cc01cc.p.xihe.cp.repository.ChatRunRepository;
import com.cc01cc.p.xihe.cp.repository.InboxRepository;
import com.cc01cc.p.xihe.cp.repository.MessageRepository;
import com.cc01cc.p.xihe.cp.repository.SessionRepository;
import com.cc01cc.p.xihe.cp.repository.SessionFollowUpItemRepository;
import com.cc01cc.p.xihe.cp.service.AgentPrincipalService;
import com.cc01cc.p.xihe.cp.service.SessionParticipantService;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;


import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * Atomic Chat submission boundary for ChatRun and user Message.
 * Agent dispatch starts only after this transaction has committed.
 */
@Service
public class ChatSubmissionService {
    /** task-542：冻结快照那一刻记一条会话级审计（fail-open，不进业务事务、失败不阻断会话）。 */
    private com.cc01cc.p.xihe.cp.audit.SessionSnapshotAudit sessionSnapshotAudit;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setSessionSnapshotAudit(
            com.cc01cc.p.xihe.cp.audit.SessionSnapshotAudit audit) {
        this.sessionSnapshotAudit = audit;
    }


    @org.springframework.beans.factory.annotation.Autowired
    private com.cc01cc.p.xihe.cp.service.ApiRequestTemplateService apiRequestTemplates;

    /**
     * task-21/F1：spawn hint 的发送端（{@link DerivedStateHintPublisher}，与终态那条走同一条 SSE 通道）。
     *
     * <p>{@code required = false} 的真实理由**不是**测试便利：事件流契约写明 SSE hint
     * 「不承诺必达」（spec/protocol/event-stream.md），derived-state API 才是事实源 ⇒ 一条提示的发送端
     * 缺席不该让 durable 的 spawn 失败。缺失时 spawn 照常提交，只是不发 hint。
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private DerivedStateHintPublisher derivedStateHints;
    public static final String SPAWN_TOOL_NAME = "spawn_agent";

    private static final int MAX_SPAWN_ARGUMENTS_PREVIEW_LENGTH = PreviewLimits.ARGUMENTS_PREVIEW_CHARS;
    private static final java.time.Duration LEASE_TTL = java.time.Duration.ofMinutes(10);
    private static final Logger logger = LoggerFactory.getLogger(ChatSubmissionService.class);

    private final ChatRunRepository chatRunRepository;
    private final InboxRepository inboxRepository;
    private final MessageRepository messageRepository;
    private final SessionRepository sessionRepository;
    private final SessionFollowUpItemRepository followUpItemRepository;
    private final GrantPrincipalPathResolver principalPathResolver;
    private final DbLockTimeout dbLockTimeout;
    private final ObjectMapper objectMapper;
    private final AgentPrincipalService agentPrincipalService;
    private final com.cc01cc.p.xihe.cp.service.SessionParticipantService sessionParticipantService;
    private final com.cc01cc.p.xihe.cp.service.BranchPathService branchPathService;
    private final EntityManager entityManager;
    private final ApprovalService approvalService;
    private final DelegationBudgetService delegationBudgetService;
    private final AuditLogger auditLogger;
    // PLAN-0470 (decision #16): cross-domain admission reads go through the
    // MCP/Context owner services inside this transaction — no direct repos.
    private final McpInvocationService mcpInvocationService;
    private final EventStoreService eventStoreService;
    // PLAN-0470 (decision #23): the attachment->Message link write is owned
    // by Files (ChatAttachmentService); this service no longer holds FileRepository.
    private final com.cc01cc.p.xihe.cp.files.ChatAttachmentService chatAttachmentService;
    private final ObjectProvider<WakeChainService> wakeChainService;
    private final ToolCallSnapshotService toolCallSnapshotService;
    // PLAN-0628 M2a (D28-35): the skills listing frozen in the same admission transaction.
    private final com.cc01cc.p.xihe.cp.skill.SkillCatalogSnapshotService skillCatalogSnapshots;
    // PLAN-0645 D45-01: the Session's bounded-concurrency admission gate (replaces single-flight).
    private final SessionRunConcurrencyGate runConcurrencyGate;
    // PLAN-0691 T1.6b: the session plugin catalog frozen in the SAME admission transaction (V143).
    private final com.cc01cc.p.xihe.cp.plugin.PluginRunCatalogSnapshotService pluginCatalogSnapshots;
    // PLAN-0642 T2.1 (D42-03): runtime model resolution for an unbound Session.
    private final ChatModelResolutionService modelResolution;
    // D-1866 (task-24): rule-based session naming (no model call) at first user message.
    private final SessionTitleDeriver sessionTitleDeriver;
    /**
     * task-931 (D-1934 / R65): the user Message must land in its own transaction. The admission
     * transaction is then free to roll back on a downstream failure without taking the user's
     * input with it. Programmatic transactions (not self-invocation) keep the isolation explicit:
     * each REQUIRES_NEW block below commits before the next one starts, so no Session row lock
     * from admission can deadlock the independent Message insert.
     */
    private final TransactionTemplate traceTransaction;

    public ChatSubmissionService(ChatRunRepository chatRunRepository,
                                 InboxRepository inboxRepository,
                                 MessageRepository messageRepository,
                                 SessionRepository sessionRepository,
                                 SessionFollowUpItemRepository followUpItemRepository,
                                 GrantPrincipalPathResolver principalPathResolver,
                                 DbLockTimeout dbLockTimeout,
                                 ObjectMapper objectMapper,
                                 AgentPrincipalService agentPrincipalService,
                                 com.cc01cc.p.xihe.cp.service.BranchPathService branchPathService,
                                 EntityManager entityManager,
                                 ApprovalService approvalService,
                                 AuditLogger auditLogger,
                                 McpInvocationService mcpInvocationService,
                                 EventStoreService eventStoreService,
                                 com.cc01cc.p.xihe.cp.files.ChatAttachmentService chatAttachmentService,
                                 ObjectProvider<WakeChainService> wakeChainService,
                                 ToolCallSnapshotService toolCallSnapshotService,
                                 com.cc01cc.p.xihe.cp.service.SessionParticipantService sessionParticipantService,
                                 DelegationBudgetService delegationBudgetService,
                                 com.cc01cc.p.xihe.cp.skill.SkillCatalogSnapshotService skillCatalogSnapshots,
                                 SessionRunConcurrencyGate runConcurrencyGate,
                                 com.cc01cc.p.xihe.cp.plugin.PluginRunCatalogSnapshotService pluginCatalogSnapshots,
                                 ChatModelResolutionService modelResolution,
                                 SessionTitleDeriver sessionTitleDeriver,
                                 PlatformTransactionManager transactionManager) {
        this.chatRunRepository = chatRunRepository;
        this.inboxRepository = inboxRepository;
        this.messageRepository = messageRepository;
        this.sessionRepository = sessionRepository;
        this.followUpItemRepository = followUpItemRepository;
        this.principalPathResolver = principalPathResolver;
        this.dbLockTimeout = dbLockTimeout;
        this.objectMapper = objectMapper;
        this.agentPrincipalService = agentPrincipalService;
        this.sessionParticipantService = sessionParticipantService;
        this.branchPathService = branchPathService;
        this.entityManager = entityManager;
        this.approvalService = approvalService;
        this.delegationBudgetService = delegationBudgetService;
        this.auditLogger = auditLogger;
        this.mcpInvocationService = mcpInvocationService;
        this.eventStoreService = eventStoreService;
        this.chatAttachmentService = chatAttachmentService;
        // PLAN-0632 native: an @Lazy injection point forces a runtime CGLIB proxy whose
        // CGLIB$FACTORY_DATA static field is not reflection-reachable (MissingReflection
        // RegistrationError at context init). ObjectProvider breaks the same construction
        // cycle without any proxy: the bean resolves on first use, from the context.
        this.wakeChainService = wakeChainService;
        this.toolCallSnapshotService = toolCallSnapshotService;
        this.skillCatalogSnapshots = skillCatalogSnapshots;
        this.runConcurrencyGate = runConcurrencyGate;
        this.pluginCatalogSnapshots = pluginCatalogSnapshots;
        this.modelResolution = modelResolution;
        this.sessionTitleDeriver = sessionTitleDeriver;
        this.traceTransaction = new TransactionTemplate(transactionManager);
        this.traceTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    public Submission create(String runId, String sessionId, String userId, String workspaceId,
                             String branchId, String idempotencyKey, String requestHash, String provider,
                             String model, String toolMode, String providerConnectionId,
                             Long connectionRevision, String leaseOwner, String requestId,
                             String content, String attachmentsJson, List<String> attachmentIds) {
        return create(runId, sessionId, userId, workspaceId, branchId, idempotencyKey, requestHash,
                provider, model, toolMode, providerConnectionId, connectionRevision,
                leaseOwner, requestId, content, attachmentsJson, attachmentIds, null);
    }

    public Submission create(String runId, String sessionId, String userId, String workspaceId,
            String branchId, String idempotencyKey, String requestHash,
            String provider, String model, String toolMode, String providerConnectionId,
            Long connectionRevision, String leaseOwner, String requestId,
            String content, String attachmentsJson, List<String> attachmentIds,
            String asParticipantId) {
        return create(runId, sessionId, userId, workspaceId, branchId, idempotencyKey,
                requestHash, provider, model, toolMode, providerConnectionId, connectionRevision,
                leaseOwner, requestId, content, attachmentsJson, attachmentIds, asParticipantId, null);
    }

    /**
     * PLAN-0665 M1/D3 (V120): same submission, plus the durable delivery audience (TO / CC
     * participant ids as JSON) written onto the user Message. {@code deliveryJson == null} keeps the
     * pre-V120 shape (no delivery record) for every non-composer caller.
     */
    public Submission create(String runId, String sessionId, String userId, String workspaceId,
            String branchId, String idempotencyKey, String requestHash,
            String provider, String model, String toolMode, String providerConnectionId,
            Long connectionRevision, String leaseOwner, String requestId,
            String content, String attachmentsJson, List<String> attachmentIds,
            String asParticipantId, String deliveryJson) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            // Callers that already own a transaction (the integration suite's rollback contract,
            // and any future in-process caller) keep the pre-R65 "one transaction" semantics:
            // the Run, the Message and the Inbox claim all roll back together with their caller.
            // The independent trace only applies to the request-thread path, which has no outer
            // transaction to belong to.
            Submission submission = persist(ChatRun.ORIGIN_USER_SUBMISSION, runId, sessionId, userId,
                    workspaceId, branchId, idempotencyKey, requestHash, provider, model, toolMode,
                    providerConnectionId, connectionRevision, leaseOwner, requestId, content,
                    attachmentsJson, attachmentIds, false, Message.VISIBILITY_USER, deliveryJson,
                    null, null);
            return narrowToResponder(submission, sessionId, asParticipantId);
        }
        // task-931 (D-1934 / R65): three independent transactions, in a fixed order.
        //
        // 1. preflight — every refusal gate (owner/principal/binding, delete, follow-up queue,
        //    run cap, branch) runs in its own transaction so a refused submission still writes
        //    nothing. The existing row-lock is released before step 2, which is what lets step 2
        //    insert the Message in a *different* transaction (an FK check cannot wait on a lock
        //    held by an unfinished admission).
        // 2. trace — the user Message lands and commits on its own, before any model resolution
        //    or Run insert. This is the durability D-1934 asks for.
        // 3. admission — the existing atomic ChatRun + Message-link transaction. A downstream
        //    failure (e.g. LLM_NOT_CONFIGURED from ChatModelResolutionService) rolls this back,
        //    but step 2 is already committed; the failure then gets its own terminal Run row so
        //    the conversation can say what happened after a reload.
        Preflight preflight = inNewTransaction(() ->
                preflight(sessionId, userId, workspaceId, branchId, false, idempotencyKey));
        Message userMessage = inNewTransaction(() ->
                persistUserMessage(sessionId, userId, workspaceId, preflight.branchId(),
                        content, attachmentsJson, attachmentIds, Message.VISIBILITY_USER, deliveryJson));

        try {
            return inNewTransaction(() -> {
                Submission submission = persist(ChatRun.ORIGIN_USER_SUBMISSION, runId, sessionId, userId,
                        workspaceId, branchId, idempotencyKey, requestHash, provider, model, toolMode,
                        providerConnectionId, connectionRevision, leaseOwner, requestId, content,
                        attachmentsJson, attachmentIds, false, Message.VISIBILITY_USER, deliveryJson,
                        preflight.branchId(), userMessage);
                return narrowToResponder(submission, sessionId, asParticipantId);
            });
        } catch (RuntimeException failure) {
            recordFailedSubmission(runId, sessionId, userId, workspaceId, preflight.branchId(),
                    idempotencyKey, requestHash, provider, model, toolMode,
                    userMessage.getId().toString(), failure);
            throw failure;
        }
    }

    /**
     * R1 (PLAN-0623): record who answered. `asParticipantId` wins (already authorized by the
     * controller); otherwise the PRIMARY participant answers; a Session with neither keeps NULL —
     * the same "never invent a responder" rule the V92 backfill follows.
     *
     * <p>`chat_runs.agent_principal_id` carries a FK to agent_principals (V92), so only an AGENT
     * responder can be recorded here. Persist has already stamped the admission responder (the
     * session_participants PRIMARY row — BL-280); the main submission narrows that stamp to the
     * actual responder, and a HUMAN responder <b>clears</b> it — the human id can never be stored,
     * and leaving the agent stamp would misname who answered (the PLAN-0669 participant
     * attribution carries the human).</p>
     */
    private Submission narrowToResponder(Submission submission, String sessionId,
                                         String asParticipantId) {
        SessionParticipantService.Responder responder = sessionParticipantService.responderFor(
                UUID.fromString(sessionId), asParticipantId);
        if (responder != null) {
            submission.run().setAgentPrincipalId(
                    SessionParticipant.KIND_AGENT.equals(responder.principalKind())
                            ? responder.principalId() : null);
        }
        return submission;
    }

    /** Creates a queue child atomically without treating its own outstanding item as a normal Chat conflict. */
    @Transactional
    public Submission createFollowUp(String runId, String sessionId, String userId, String workspaceId,
                                    String branchId, String idempotencyKey, String requestHash, String provider,
                                    String model, String toolMode, String providerConnectionId,
                                    Long connectionRevision, String leaseOwner, String requestId,
                                    String content, String attachmentsJson, List<String> attachmentIds) {
        return persist(ChatRun.ORIGIN_USER_SUBMISSION, runId, sessionId, userId, workspaceId,
                branchId, idempotencyKey, requestHash, provider, model, toolMode, providerConnectionId,
                connectionRevision, leaseOwner, requestId, content, attachmentsJson, attachmentIds,
                true, Message.VISIBILITY_USER, null,
                null, null);
    }

    /**
     * PLAN-0489 决策 #7: durable ChatRun carrier for an idle-session scheduled
     * wakeup — same atomic ChatRun + user Message persist as a user submission
     * (status=accepted), provenance origin=scheduled, hung on the existing
     * target Session (never a spawn child). Lease/registry handoff is owned by
     * the dispatch caller, mirroring the spawn Run (leaseOwner stays null here).
     */
    @Transactional
    public Submission createScheduled(String runId, String sessionId, String userId, String workspaceId,
                                      String branchId, String idempotencyKey, String requestHash, String provider,
                                      String model, String toolMode, String providerConnectionId,
                                      Long connectionRevision, String leaseOwner, String requestId,
                                      String content, String attachmentsJson, List<String> attachmentIds) {
        return createScheduled(runId, sessionId, userId, workspaceId, branchId, idempotencyKey, requestHash,
                provider, model, toolMode, providerConnectionId, connectionRevision, leaseOwner, requestId,
                content, attachmentsJson, attachmentIds, Message.VISIBILITY_USER);
    }

    /**
     * PLAN-0630 M5b / D3: the wake path persists its instruction with
     * {@link Message#VISIBILITY_INTERNAL}, so the prompt reaches the model without ever rendering
     * as a user turn in the conversation.
     */
    @Transactional
    public Submission createScheduled(String runId, String sessionId, String userId, String workspaceId,
                                      String branchId, String idempotencyKey, String requestHash, String provider,
                                      String model, String toolMode, String providerConnectionId,
                                      Long connectionRevision, String leaseOwner, String requestId,
                                      String content, String attachmentsJson, List<String> attachmentIds,
                                      String messageVisibility) {
        return persist(ChatRun.ORIGIN_SCHEDULED, runId, sessionId, userId, workspaceId,
                branchId, idempotencyKey, requestHash, provider, model, toolMode, providerConnectionId,
                connectionRevision, leaseOwner, requestId, content, attachmentsJson, attachmentIds,
                false, messageVisibility, null,
                null, null);
    }

    /**
     * BL-283 (PLAN-0660 T2.1 family): the wake path must treat "the Session is at its run cap" as a
     * <b>value</b>, not as an exception escaping this transactional boundary.
     *
     * <p>Why the exception is poisonous: {@code createScheduled} is {@code REQUIRED}, so it joins the
     * caller's transaction. A {@code 409 CHAT_IN_PROGRESS} thrown inside it crosses a transactional
     * proxy, Spring marks that <b>shared</b> transaction rollback-only, and the caller's later commit
     * fails with {@code UnexpectedRollbackException} — the deferred follow-up enqueue and the wake
     * audit were rolled back with it (BL-283: the wake neither ran nor left a "deferred" fact).</p>
     *
     * <p>Why catching here is safe: {@code persist} runs the admission gate
     * ({@code rejectConcurrentSubmission}) <b>before</b> it writes the Run or the user Message, and the
     * wake path's Session already has a principal (so {@code bindOrValidateAgentSession} only takes the
     * row lock, it does not bind). A caught refusal therefore leaves the transaction equivalent to
     * "never attempted"; the row lock is released at commit/rollback as usual.</p>
     *
     * <p>Only {@code CHAT_IN_PROGRESS} is converted to an empty result — every other failure (DB,
     * permission, principal mismatch) still throws, so real errors are never swallowed.</p>
     */
    @Transactional
    public Optional<Submission> tryCreateScheduled(String runId, String sessionId, String userId, String workspaceId,
                                                   String branchId, String idempotencyKey, String requestHash,
                                                   String provider, String model, String toolMode,
                                                   String providerConnectionId, Long connectionRevision,
                                                   String leaseOwner, String requestId, String content,
                                                   String attachmentsJson, List<String> attachmentIds,
                                                   String messageVisibility) {
        try {
            // Self-invocation on purpose: the annotation is already active on this method, and going
            // through the proxy again would just re-enter the same (REQUIRED) transaction.
            return Optional.of(createScheduled(runId, sessionId, userId, workspaceId, branchId,
                    idempotencyKey, requestHash, provider, model, toolMode, providerConnectionId,
                    connectionRevision, leaseOwner, requestId, content, attachmentsJson, attachmentIds,
                    messageVisibility));
        } catch (CpApiException refused) {
            if (!"CHAT_IN_PROGRESS".equals(refused.getCode())) {
                throw refused;
            }
            logger.info("[LIFECYCLE] service=cp event=chat_admission_deferred sessionId={} reason=run_cap",
                    sessionId);
            return Optional.empty();
        }
    }

    /**
     * PLAN-0669 M1/D2 froze this as the ONE assistant write point (durable actor attribution,
     * one resolution per Message). task-40 §3 N2' keeps it that way: a second write site would
     * have re-derived {@code messages.participant_id} and the branch stamp on its own, which is
     * exactly the drift that comment was written to prevent. What varies between call reasons is
     * therefore expressed as ONE concept here — the {@link AssistantWriteKind} — not as a parallel
     * method.
     */
    public enum AssistantWriteKind {
        /** The model's own reply: it owns the Run's {@code assistant_message_id} pointer, carries
         *  the tool-call snapshot, and may open a wake chain from mentions in the text
         *  (PLAN-0624 M3). */
        MODEL_RESPONSE(true, true, true),
        /** An agent-initiated handoff line (POST /internal/v1/chat/runs/{runId}/to). It renders in
         *  the session under the CALLING Run — that is what "告知" means on screen — but it must not
         *  take over {@code assistant_message_id} (the real answer stays the Run's reply, and a
         *  pointer that moves makes the reply invisible to trace readers), must not copy the Run's
         *  tool-call snapshot onto a second message, and must not re-open the mention chain, because
         *  its audience is dispatched explicitly by the caller. */
        AGENT_HANDOFF(false, false, false);

        private final boolean stampsRunPointer;
        private final boolean carriesToolCalls;
        private final boolean triggersWakeChain;

        AssistantWriteKind(boolean stampsRunPointer, boolean carriesToolCalls,
                           boolean triggersWakeChain) {
            this.stampsRunPointer = stampsRunPointer;
            this.carriesToolCalls = carriesToolCalls;
            this.triggersWakeChain = triggersWakeChain;
        }
    }

    /**
     * Persists an assistant response and links it to its Run in the existing order.
     *
     * <p>PLAN-0572 D1=A/D5: the Message carries a bounded snapshot of this Run's
     * tool calls; a terminal tool-only turn (blank assistant text) is persisted
     * when the snapshot is non-empty. Returns {@code null} when there is nothing
     * renderable to persist.</p>
     *
     * <p>PLAN-0669 M1/D2 (V121): this is the single assistant-write point, so it also stamps the
     * durable actor attribution ({@code messages.participant_id}) — one resolution per Message, no
     * per-dispatch-site duplication.</p>
     *
     * <p>PLAN-0761 (BL-555): the same point writes the Run's reasoning text. A reasoning-only turn
     * (a model that thought without emitting final text) is persisted too — the null-check below
     * treats reasoning as renderable content in its own right, while {@code assistantChars} on the
     * Run keeps counting text only (reasoning is not part of the assistant reply length).</p>
     */
    public String persistAssistantResponse(String sessionId, String runId, String assistantContent,
                                           String reasoningContent) {
        return persistAssistantResponse(sessionId, runId, assistantContent, reasoningContent,
                AssistantWriteKind.MODEL_RESPONSE);
    }

    /**
     * task-40 §3 N2': the single assistant write point with the write reason named.
     *
     * <p>The two behaviours a handoff must NOT inherit are asserted by tests in both directions
     * ({@code ChatSubmissionServiceHandoffWriteTest}): with {@link AssistantWriteKind#AGENT_HANDOFF}
     * the Run's {@code assistant_message_id} keeps pointing at the model reply, and
     * {@code WakeChainService.onAssistantContent} is not entered — the audience of a handoff is
     * dispatched by {@code WakeFanOutService}, and a second chain would have to be refused as a
     * duplicate hop instead of simply not existing.</p>
     */
    public String persistAssistantResponse(String sessionId, String runId, String assistantContent,
                                           String reasoningContent, AssistantWriteKind kind) {
        // Preserve the existing repository commit boundaries by keeping this method non-transactional.
        String toolCalls = kind.carriesToolCalls ? toolCallSnapshotService.snapshotJson(sessionId, runId) : null;
        String content = assistantContent == null ? "" : assistantContent;
        String reasoning = reasoningContent == null || reasoningContent.isBlank() ? null : reasoningContent;
        if (content.isBlank() && toolCalls == null && reasoning == null) {
            return null;
        }
        Message assistantMessage = new Message(sessionId, MessageRole.ASSISTANT, content);
        assistantMessage.setRunId(runId);
        assistantMessage.setToolCalls(toolCalls);
        assistantMessage.setReasoning(reasoning);
        var ownerRun = chatRunRepository.findById(UUID.fromString(runId));
        ownerRun.ifPresent(run -> assistantMessage.setBranchId(run.getBranchId()));
        assistantMessage.setParticipantId(resolveResponderParticipantId(sessionId, ownerRun.orElse(null)));
        messageRepository.save(assistantMessage);
        if (kind.stampsRunPointer) {
            ownerRun.ifPresent(run -> {
                run.setAssistantMessageId(assistantMessage.getId().toString());
                chatRunRepository.save(run);
            });
        }
        if (kind.triggersWakeChain) {
            // PLAN-0624 M3: agent 产出里的提及开链（深度/环检查在 WakeChainService）。
            // ObjectProvider on the constructor (was @Lazy — see the assignment comment):
            // WakeChainService → WakeDispatchService →
            // SessionWakeupService → this service is a cycle; the proxy breaks it.
            //
            // task-66①: the chain also returns the tokens it could not resolve. The Message just
            // written above is the only place a human can actually SEE that a name missed — the
            // durable wake_dispatch row (auditUnresolvedMention) is invisible in the session, which
            // is exactly the gap this card closes. Parse stays single-source in the chain.
            List<String> unresolvedMentions = wakeChainService.getObject()
                    .onAssistantContent(sessionId, runId, content);
            patchUnresolvedDelivery(assistantMessage, unresolvedMentions);
        }
        return assistantMessage.getId().toString();
    }

    /**
     * task-66① / D-1884-B：把 roster 解析不掉的原文 token 挂到**产生它的那条消息**的既有投递投影上。
     *
     * <p>为什么是既有概念：{@code messages.delivery}（V120 / PLAN-0665 D3 的 jsonb）本就是这条消息的
     * 受众记录，读面 {@code MessageReadService.putDelivery} 已对任何消息投影它，UI 的投递行
     * （{@code deliveryView.resolveDelivery}）也已对任何一行渲染「发送→/抄送→」。新增键
     * {@code unresolved} 只是把「没送出去」放进同一格，不引入新角色、新事件名、新表、新 wire。</p>
     *
     * <p>被否决的形态：{@code SYSTEM} 消息（公开契约 {@code SessionMessage.role} 只有
     * {@code [USER, ASSISTANT]}）、新 SSE 事件名、{@code message.errorCode}（那是 Run 级失败语义，
     * 而这条 Run 是 {@code succeeded}，拿它标未送达等于谎报健康）、{@code user_question}、
     * {@code user_channel_hint}。</p>
     *
     * <p>与 {@code WakeChainService} 的「原文 token 不进 durable 事件」并不冲突：那条规则防的是把
     * 模型输出写进会被喂回上下文的事件流；这里写的是消息自身的元数据，而同一段原文本来就已经在
     * <p>UI 必须按纯文本渲染（它不是 id，不参与花名册匹配）。</p>
     *
     * <p>task-66② (D-1884-B)：同一个方法服务**两条路径**，所以它是 public——
     * ① agent 路径由 {@link #persistAssistantResponse} 在写完 assistant 行后调用（投影在
     * 说那句话的那条消息上）；② 人路径由 {@code ChatController} 在解析完 composer 正文后
     * 对**刚提交的 user 行**调用。两条路径共用一份投影代码是刻意的：出现第二份实现就等于
     * 允许两边对「什么算未送达」各说各话，而那正是这张卡要消灭的分歧。</p>
     */
    public void patchUnresolvedDelivery(Message message, List<String> unresolvedTokens) {
        if (message == null || unresolvedTokens == null || unresolvedTokens.isEmpty()) {
            return;
        }
        ObjectNode delivery = objectMapper.createObjectNode();
        String existing = message.getDelivery();
        if (existing != null && !existing.isBlank()) {
            try {
                delivery = (ObjectNode) objectMapper.readTree(existing);
            } catch (JsonProcessingException malformed) {
                // Same fail-soft rule as the read projection: a broken payload is replaced, never
                // propagated — and it is never silent.
                logger.warn("[LIFECYCLE] service=cp event=message_delivery_projection_failed messageId={} "
                                + "errorType={}", message.getId(),
                        malformed.getClass().getSimpleName());
                delivery = objectMapper.createObjectNode();
            }
        }
        var array = delivery.putArray("unresolved");
        unresolvedTokens.forEach(array::add);
        message.setDelivery(delivery.toString());
        messageRepository.save(message);
    }

    /**
     * PLAN-0669 D2: the responder participant for this Run, resolved once at the single
     * assistant-write point so every dispatch path gets the same answer.
     *
     * <p>PLAN-0689 A1 (T1.1 / design §3-A): the chain is single-source — ①
     * {@code chat_runs.agent_principal_id}, the responder recorded at admission; ② nothing ⇒
     * {@code null}. The former step "fall back to {@code sessions.agent_principal_id}" is gone with
     * the column: every persisted Run now stamps its own responder at admission, so a Run without one
     * genuinely has no responder. Never guess PRIMARY here: the attribution feeds a user-visible
     * badge, and a wrong actor is worse than an absent one (review round-01 §2).</p>
     */
    private UUID resolveResponderParticipantId(String sessionId, ChatRun run) {
        UUID principalId = run == null ? null : run.getAgentPrincipalId();
        if (principalId == null) {
            return null;
        }
        return sessionParticipantService
                .participantIdForPrincipal(parseUuidOrNull(sessionId, "message_attribution"), principalId)
                .orElse(null);
    }

    /**
     * Best-effort UUID parse for attribution inputs. A malformed id must never break assistant
     * persistence (the Message is already durable-worthy); it degrades to "no attribution" with a
     * greppable warn instead of an exception on the terminal path.
     */
    private UUID parseUuidOrNull(String value, String event) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return UUID.fromString(value);
        } catch (IllegalArgumentException invalidUuid) {
            logger.warn("[LIFECYCLE] service=cp event={} reason={} valueLength={}", event,
                    invalidUuid.getClass().getSimpleName(), value.length());
            return null;
        }
    }

    public Optional<SubmissionReplay> findSubmissionReplay(String userId, String sessionId,
                                                            String idempotencyKey, String requestHash) {
        ChatRun existingRun = chatRunRepository
                .findByUserIdAndSessionIdAndIdempotencyKey(userId, sessionId, idempotencyKey)
                .orElse(null);
        if (existingRun == null) {
            return Optional.empty();
        }
        if (!ChatRun.ORIGIN_USER_SUBMISSION.equals(existingRun.getOrigin())) {
            throw new CpApiException(HttpStatus.CONFLICT, "IDEMPOTENCY_KEY_CONFLICT",
                    "Idempotency-Key belongs to a derived run");
        }
        if (!requestHash.equals(existingRun.getRequestHash())) {
            throw new CpApiException(HttpStatus.CONFLICT, "IDEMPOTENCY_KEY_CONFLICT",
                    "Idempotency-Key was already used for a different request");
        }
        return Optional.of(new SubmissionReplay(existingRun.getStatus(), existingRun.getOrigin(),
                existingRun.getSessionId(), existingRun.getId(), existingRun.getProviderConnectionId(),
                existingRun.getConnectionRevision(), existingRun.getUserMessageId(),
                existingRun.getTerminalOutcome(), existingRun.getErrorCode()));
    }

    public void persistRunStatus(ChatRun run, String status) {
        // Keep the status save at the same repository transaction boundary as the Controller path.
        run.setStatus(status);
        chatRunRepository.save(run);
    }

    @Transactional(readOnly = true)
    public SpawnInvocation prepareSpawnInvocation(String parentRunId, String toolCallId) {
        requireUuid(parentRunId, "parentRunId");
        requireUuid(toolCallId, "toolCallId");

        ChatRun parentRun = chatRunRepository.findById(UUID.fromString(parentRunId))
                .orElseThrow(() -> new CpApiException(HttpStatus.NOT_FOUND, "SPAWN_PARENT_RUN_NOT_FOUND",
                        "Parent run or session not found"));
        Session parentSession = sessionRepository.findById(UUID.fromString(parentRun.getSessionId()))
                .orElseThrow(() -> new CpApiException(HttpStatus.NOT_FOUND, "SPAWN_PARENT_RUN_NOT_FOUND",
                        "Parent run or session not found"));
        if (parentSession.isArchived()
                || !parentSession.getUserId().equals(parentRun.getUserId())
                || !parentSession.getWorkspaceId().equals(parentRun.getWorkspaceId())) {
            throw spawnProvenanceConflict("Spawn parent Session and Run do not match");
        }
        requireWorkspaceSpawn(parentRun, parentSession);

        // PLAN-0464 T2.1: spawn provenance is the Chat domain (Run/Session) plus
        // the 0463 execution-domain invocation row, never a Ledger item.
        McpInvocationService.SpawnInvocationView invocation = requireSpawnInvocation(parentRunId, toolCallId);
        validateSpawnInvocation(parentRunId, invocation);
        SpawnArguments arguments = deriveSpawnArguments(invocation.argumentsPreview());
        return new SpawnInvocation(parentRunId, toolCallId, parentSession.getId().toString(),
                invocation.id(), parentRun.getUserId(), parentRun.getWorkspaceId(),
                uuidStr(parentRun.getAgentPrincipalId()), createSpawnAuthorizationBody(arguments),
                arguments.targetAgentPrincipalId());
    }

    public void validateSpawnMcpArguments(SpawnInvocation invocation, String mcpBody) {
        if (mcpBody == null || mcpBody.isBlank()) {
            throw invalidSpawnArguments();
        }
        try {
            JsonNode request = objectMapper.reader()
                    .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .readTree(mcpBody);
            JsonNode params = request == null ? null : request.get("params");
            JsonNode requestArguments = params == null ? null : params.get("arguments");
            JsonNode expectedBody = objectMapper.readTree(invocation.authorizationBody());
            JsonNode expectedArguments = expectedBody.path("params").path("arguments");
            if (request == null || !"tools/call".equals(request.path("method").asText())
                    || params == null || !SPAWN_TOOL_NAME.equals(params.path("name").asText())
                    || requestArguments == null || !requestArguments.isObject()
                    || !requestArguments.equals(expectedArguments)) {
                throw new CpApiException(HttpStatus.CONFLICT, "SPAWN_ARGUMENTS_CHANGED",
                        "MCP spawn arguments do not match the durable Agent tool call");
            }
        } catch (JsonProcessingException e) {
            logger.warn("[LIFECYCLE] service=cp event=spawn_mcp_arguments_rejected failureType={}",
                    e.getClass().getSimpleName());
            throw invalidSpawnArguments();
        }
    }

    @Transactional
    public SpawnResult createSpawnFromParent(String parentRunId, String toolCallId,
                                            SpawnAuthorization authorization) {
        requireUuid(parentRunId, "parentRunId");
        requireUuid(toolCallId, "toolCallId");
        if (authorization == null || authorization.authorizationBody() == null) {
            throw new CpApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "Spawn authorization is required");
        }

        LockedSpawnParent lockedParent = lockSpawnParent(parentRunId, null, null, null,
                () -> new CpApiException(HttpStatus.NOT_FOUND, "SPAWN_PARENT_RUN_NOT_FOUND",
                        "Parent run or session not found"));
        ChatRun parentRun = lockedParent.run();
        Session parentSession = lockedParent.session();
        requireWorkspaceSpawn(parentRun, parentSession);
        // Admission runs before any durable read: a terminal/dead parent run
        // rejects the spawn with the domain conflict code, not a lookup miss.
        requireActiveParentRunForSpawn(parentRun);

        // PLAN-0464 T2.1: provenance comes from the 0463 invocation row plus the
        // locked Chat domain, never from a Ledger root/item.
        McpInvocationService.SpawnInvocationView invocation = requireSpawnInvocation(parentRunId, toolCallId);
        validateSpawnInvocation(parentRunId, invocation);

        SpawnArguments arguments = deriveSpawnArguments(invocation.argumentsPreview());
        String content = arguments.prompt();
        String authorizationBody = createSpawnAuthorizationBody(arguments);
        if (!authorizationBody.equals(authorization.authorizationBody())) {
            throw new CpApiException(HttpStatus.CONFLICT, "SPAWN_ARGUMENTS_CHANGED",
                    "Durable spawn arguments changed after authorization");
        }
        String requestHash = ChatRequestHash.calculate(objectMapper, content, parentRun.getProvider(),
                parentRun.getModel(), parentRun.getToolMode(), List.of(), Map.of());

        // The spawn idempotency key is the canonical tool call id: a stable
        // execution-domain identity instead of a retired Ledger row id.
        String idempotencyKey = toolCallId;
        ChatRun existingSpawn = chatRunRepository
                .findByUserIdAndIdempotencyKeyAndOrigin(parentRun.getUserId(), idempotencyKey,
                        ChatRun.ORIGIN_SPAWN)
                .orElse(null);
        if (existingSpawn != null) {
            if (!requestHash.equals(existingSpawn.getRequestHash())) {
                throw idempotencyConflict();
            }
            if (!parentRunId.equals(existingSpawn.getWaitingOnRunId())
                    || !toolCallId.equals(existingSpawn.getWaitingToolCallId())) {
                throw spawnProvenanceConflict("Existing child run is not linked from its parent spawn call");
            }
            Session existingSession = sessionRepository
                    .findByIdForUpdate(UUID.fromString(existingSpawn.getSessionId()))
                    .orElseThrow(() -> new IllegalStateException("Spawn session is missing"));
            entityManager.refresh(existingSession);
            return new SpawnResult(existingSession.getId().toString(), existingSpawn.getId().toString(),
                    childAgentPrincipalIdFor(arguments, parentRun), parentRun.getWorkspaceId());
        }

        // task-1232 A2 (D-1958): a Run may spawn at most one child. The V39 unique index only refuses
        // a repeat of the SAME toolCallId (the idempotent replay above); a second, different toolCallId
        // from the same Run used to create a second child silently. The spawn edge is counted from the
        // durable session provenance while lockSpawnParent holds the parent Run row lock, so two
        // concurrent spawns cannot both pass. Refusal is explicit — never a silent replay.
        if (!sessionRepository.findBySpawnedFromRunIdAndKind(parentRun.getId(), Session.KIND_SPAWN).isEmpty()) {
            throw new CpApiException(HttpStatus.CONFLICT, "SPAWN_LIMIT_REACHED",
                    "This Run already spawned a child; a Run may spawn at most one child");
        }

        // PLAN-0407 T2.5：cancel 获胜拒绝新 spawn——门在 child Session 创建之前，
        // 拒绝路径零写入。PLAN-0464 把同一门提到 invocation 读取之前，使死 run
        // 报 admission conflict 而不是 lookup miss（行锁内状态不可能并发变化）。

        // PLAN-0678 T2.2 (BL-347): a NULL-principal parent must be refused explicitly. Before this,
        // the child copied the parent's NULL principal and persist() stamped NULL again, so the spawn
        // chain produced runs no memory/skill component could resolve. Same guard shape as the other
        // derived path, but with its own diagnostic code so the refusal is not mistaken for a
        // permission/approval problem.
        //
        // PLAN-0689 A1 (T1.1 / design §3-C): the fact source is the initiating Run, not the parent
        // Session column — the column is being dropped, and the Run responder is what the child
        // actually inherits (invariant §2.4 "spawn 只继承发起者").
        if (arguments.targetAgentPrincipalId() == null && parentRun.getAgentPrincipalId() == null) {
            throw parentPrincipalMissing();
        }
        // PLAN-0689 A7/D-54 (P0-0c): the snapshot column survives as the authorization input, so a
        // NULL snapshot still means "the parent Session has no bound agent identity" — restore the
        // gate A6 deleted with the column it (wrongly) assumed would disappear.
        if (parentSession.getAgentPermissionsSnapshot() == null) {
            throw agentSessionForbidden();
        }

        // PLAN-0630 M1: the delegation budget gate. Position is load-bearing (INV-8 + INV-1) and must
        // stay between the idempotency replay above and consumeApprovedGrant below:
        //   - BEFORE the replay: a retry of the SAME tool call would be refused by the budget, because
        //     the child it already created is the slot that makes the tree look full — the idempotency
        //     contract ("same toolCallId replays the existing run") would break.
        //   - AFTER consumeApprovedGrant: a refusal would burn the user's one-shot approval.
        // It also has to sit inside the parent Session+Run row locks (lockSpawnParent above), otherwise
        // two concurrent spawns both read a snapshot without each other and overshoot.
        delegationBudgetService.requireWithinBudget(parentSession, parentRun, toolCallId);

        // PLAN-0689 A6 (design §3-B/B1): the child's cap used to be the intersection of the parent
        // Session's frozen snapshot with the chosen principal's current cap. That input is dropped —
        // a run's cap is resolved live from its own principal (run stamp / lease cap) — while the
        // snapshot column survives (A7/D-54) as an authorization input: the write below stores the
        // PRIMARY's binding-time cap. The child principal's active binding is still re-validated
        // below in persist() → bindOrValidateAgentSession → resolveAgent + requireActiveWorkspaceBinding.
        if (authorization.approvalGrantId() != null
                && !approvalService.consumeApprovedGrant(authorization.approvalGrantId(), parentRun.getUserId(),
                        parentRun.getWorkspaceId(), parentSession.getId().toString(), SPAWN_TOOL_NAME,
                        authorizationBody)) {
            throw new CpApiException(HttpStatus.FORBIDDEN, "APPROVAL_GRANT_INVALID",
                    "Spawn approval grant is invalid or no longer usable");
        }

        // PLAN-0689 A6 (design §3-C / invariant §2.4): the child inherits the *initiating Run's*
        // principal — never the parent Session column. One local is threaded through the four uses
        // below so the roster row, the child Run stamp and the audit detail cannot disagree.
        //
        // No Session principal column is written here any more (V133/A7 drops it): the child is
        // admitted through its PRIMARY participant row (ensurePrimaryParticipant below), which is
        // what SessionReadService (A2c) reads. Only the snapshot column survives (A7/D-54), and a
        // child whose roster row is missing still fails closed with 403 in persist() → resolveAgent().
        String childAgentPrincipalId = childAgentPrincipalIdFor(arguments, parentRun);
        Session childSession = new Session(parentRun.getWorkspaceId(), parentRun.getUserId(),
                parentSession.getTitle());
        childSession.setId(UUID.randomUUID());
        childSession.setKind(Session.KIND_SPAWN);
        childSession.setSpawnedFromSessionId(parentSession.getId());
        childSession.setSpawnedFromRunId(parentRun.getId());
        childSession.setSpawnedAt(Instant.now());
        // PLAN-0689 A7/D-54 (P0-0): the snapshot column survives as the authorization input; write the
        // PRIMARY's binding-time cap from the same single entry the create/fork paths use.
        childSession.setAgentPermissionsSnapshot(agentPrincipalService.resolveCapFor(
                childAgentPrincipalId, parentRun.getWorkspaceId()));
        if (sessionSnapshotAudit != null) {
            sessionSnapshotAudit.frozen(childSession);
        }
        childSession.setModelProvider(parentSession.getModelProvider());
        childSession.setModelName(parentSession.getModelName());
        childSession.setProviderConnectionId(parentSession.getProviderConnectionId());
        childSession.setConnectionRevision(parentSession.getConnectionRevision());
        childSession.setApprovalMode(parentSession.getApprovalMode());
        childSession.setPermissionTier(parentSession.getPermissionTier());
        childSession.setContextTemplateLayer(parentSession.getContextTemplateLayer());
        childSession.setContextTemplateId(parentSession.getContextTemplateId());
        childSession.setContextTemplateVersion(parentSession.getContextTemplateVersion());
        sessionRepository.save(childSession);
        // PLAN-0630 M1 (BL-192 / D23-13): a spawn child is a standard Session (README frozen ruling
        // #1), so it must own exactly one PRIMARY — the same rule as create (SessionService.java:139)
        // and fork (SessionService.java:173). Without it the child's roster is empty, so the 0624
        // mention/wake chain silently no-ops inside the sub-conversation (the agent there could never
        // wake anyone, and there was no "primary speaker" row either).
        // Existing spawn children are deliberately NOT backfilled: XH has no deployment surface
        // (0625 D25-19 precedent), so the fix covers new children only.
        sessionParticipantService.ensurePrimaryParticipant(childSession.getId(),
                childAgentPrincipalId);

        String requestId = UUID.randomUUID().toString();
        String childRunId = UUID.randomUUID().toString();
        String childBranchId = branchPathService.ensureRootBranchId(childSession.getId().toString());
        Submission created = persist(ChatRun.ORIGIN_SPAWN, childRunId, childSession.getId().toString(),
                parentRun.getUserId(), parentRun.getWorkspaceId(), childBranchId, idempotencyKey,
                requestHash,
                parentRun.getProvider(), parentRun.getModel(), parentRun.getToolMode(),
                parentRun.getProviderConnectionId(), parentRun.getConnectionRevision(), null, requestId,
                content, "[]", List.of(), false, Message.VISIBILITY_USER, null,
                null, null);
        // PLAN-0464 T2.1: the waiting link lives on the child run row itself.
        ChatRun childRun = created.run();
        childRun.setWaitingOnRunId(parentRun.getId().toString());
        childRun.setWaitingToolCallId(invocation.toolCallId());
        chatRunRepository.save(childRun);
        publishSpawnedHint(parentSession.getId().toString(), childSession.getId().toString(),
                childRun.getId().toString());

        com.fasterxml.jackson.databind.node.ObjectNode detail = objectMapper.createObjectNode();
        detail.put("authorizationAction", "SPAWN_AGENT");
        detail.put("parentSessionId", parentSession.getId().toString());
        detail.put("parentRunId", parentRun.getId().toString());
        detail.put("parentToolCallId", invocation.toolCallId());
        detail.put("parentInvocationId", invocation.id().toString());
        detail.put("childSessionId", childSession.getId().toString());
        detail.put("childRunId", created.run().getId().toString());
        detail.put("agentPrincipalId", childAgentPrincipalId);
        if (authorization.approvalGrantId() != null) {
            detail.put("approvalRequestId", authorization.approvalGrantId());
        }
        auditLogger.recordDurableChange(parentRun.getUserId(), parentRun.getWorkspaceId(),
                "agent_spawn_created", "chat_session", childSession.getId().toString(), detail.toString());

        return new SpawnResult(childSession.getId().toString(), created.run().getId().toString(),
                childAgentPrincipalId, parentRun.getWorkspaceId());
    }

    /**
     * PLAN-0655: the canonical spawn body for a human-authored delegation task. The same shape the
     * MCP surface produces, so approval reuse keys (sessionId + tool + canonical hash) behave the
     * same on both surfaces — one grant can approve either channel without a second mechanism.
     */
    public String delegationAuthorizationBody(String task) {
        return createSpawnAuthorizationBody(task);
    }

    /**
     * PLAN-0655: create the delegated child Session + its first Run (task as the user Message).
     * INV-8 ordering mirrors createSpawnFromParent: idempotency replay, then the budget gate, then
     * the one-shot approval consume, then the rows — so a replay never re-pays the budget and a
     * budget refusal never burns the approval.
     *
     * <p>Provenance is complete by construction: the terminal-settlement path rejects a spawn child
     * without {@code spawned_from_{session,run}_id} + a waiting link (ChatRunTerminalService.
     * lockParentLink), so the child carries the parent session's latest run as its provenance anchor
     * and the idempotency key as the waiting tool-call id. The waiting link is bookkeeping only — the
     * human route never waits on the parent run.</p>
     */
    @Transactional
    public SpawnResult createDelegation(String parentRunId, String agentPrincipalId, String task,
                                        String idempotencyKey, SpawnAuthorization authorization) {
        requireUuid(parentRunId, "parentRunId");
        requireUuid(agentPrincipalId, "agentPrincipalId");
        if (task == null || task.isBlank() || task.length() > 4000) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "task must be 1..4000 characters");
        }
        if (authorization == null || authorization.authorizationBody() == null) {
            throw new CpApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "Delegation authorization is required");
        }

        LockedSpawnParent lockedParent = lockSpawnParent(parentRunId, null, null, null,
                () -> new CpApiException(HttpStatus.NOT_FOUND, "SPAWN_PARENT_RUN_NOT_FOUND",
                        "Parent run or session not found"));
        ChatRun parentRun = lockedParent.run();
        Session parentSession = lockedParent.session();

        // PLAN-0678 T2.2 (BL-347): the same refusal on the human delegation route. The child names
        // its own principal, but a NULL-principal parent still means the derived chain has no
        // trustworthy owner; refuse with the shared diagnostic code instead of deriving silently.
        // PLAN-0689 A6 (R1/design §3-C): "the parent" is the initiating Run — the Session column is
        // being dropped and was only ever a copy of this value.
        if (parentRun.getAgentPrincipalId() == null) {
            throw parentPrincipalMissing();
        }

        // Idempotency replay first: a retry of the SAME key must not re-pay the budget.
        ChatRun existing = chatRunRepository
                .findByUserIdAndIdempotencyKeyAndOrigin(parentRun.getUserId(), idempotencyKey,
                        ChatRun.ORIGIN_SPAWN)
                .orElse(null);
        if (existing != null) {
            Session existingSession = sessionRepository
                    .findByIdForUpdate(UUID.fromString(existing.getSessionId()))
                    .orElseThrow(() -> new IllegalStateException("Delegation session is missing"));
            // PLAN-0689 A6 (R1): replay echoes the principal the existing child Run was stamped with —
            // the Run column is the fact source, the Session column is a copy awaiting the drop.
            return new SpawnResult(existingSession.getId().toString(), existing.getId().toString(),
                    uuidStr(existing.getAgentPrincipalId()), existingSession.getWorkspaceId());
        }

        // INV-8: budget BEFORE the approval consume (below), inside the parent Session+Run locks.
        DelegationRefusedException budget = null;
        try {
            delegationBudgetService.requireWithinBudget(parentSession, parentRun, idempotencyKey);
        } catch (DelegationRefusedException refused) {
            budget = refused;
        }
        if (budget != null) {
            throw budget;
        }

        if (authorization.approvalGrantId() != null
                && !approvalService.consumeApprovedGrant(authorization.approvalGrantId(),
                        parentRun.getUserId(), parentRun.getWorkspaceId(),
                        parentSession.getId().toString(), SPAWN_TOOL_NAME,
                        authorization.authorizationBody())) {
            throw new CpApiException(HttpStatus.FORBIDDEN, "APPROVAL_GRANT_INVALID",
                    "Delegation approval grant is invalid or no longer usable");
        }

        // Chosen principal: must be visible/bound in this workspace; resolveCapFor fails closed with
        // its own 404/409 code, which the contract maps verbatim.
        JsonNode childPermissions = agentPrincipalService.resolveCapFor(
                UUID.fromString(agentPrincipalId), UUID.fromString(parentRun.getWorkspaceId()));

        String requestHash = ChatRequestHash.calculate(objectMapper, task,
                parentRun.getProvider(), parentRun.getModel(), parentRun.getToolMode(),
                List.of(), Map.of());

        Session childSession = new Session(parentRun.getWorkspaceId(), parentRun.getUserId(),
                parentSession.getTitle());
        childSession.setId(UUID.randomUUID());
        childSession.setKind(Session.KIND_SPAWN);
        childSession.setSpawnedFromSessionId(parentSession.getId());
        childSession.setSpawnedFromRunId(parentRun.getId());
        childSession.setSpawnedAt(Instant.now());
        // PLAN-0689 A7/D-54 (P0-3): retained snapshot = the child PRIMARY's binding-time cap;
        // resolveCapFor above already carried the D-49 active-binding gate.
        childSession.setAgentPermissionsSnapshot(childPermissions);
        if (sessionSnapshotAudit != null) {
            sessionSnapshotAudit.frozen(childSession);
        }
        childSession.setModelProvider(parentSession.getModelProvider());
        childSession.setModelName(parentSession.getModelName());
        childSession.setProviderConnectionId(parentSession.getProviderConnectionId());
        childSession.setConnectionRevision(parentSession.getConnectionRevision());
        childSession.setApprovalMode(parentSession.getApprovalMode());
        childSession.setPermissionTier(parentSession.getPermissionTier());
        childSession.setContextTemplateLayer(parentSession.getContextTemplateLayer());
        childSession.setContextTemplateId(parentSession.getContextTemplateId());
        childSession.setContextTemplateVersion(parentSession.getContextTemplateVersion());
        sessionRepository.save(childSession);
        sessionParticipantService.ensurePrimaryParticipant(childSession.getId(), agentPrincipalId);

        String requestId = UUID.randomUUID().toString();
        String childRunId = UUID.randomUUID().toString();
        String childBranchId = branchPathService.ensureRootBranchId(childSession.getId().toString());
        Submission created = persist(ChatRun.ORIGIN_SPAWN, childRunId, childSession.getId().toString(),
                parentRun.getUserId(), parentRun.getWorkspaceId(), childBranchId, idempotencyKey,
                requestHash, parentRun.getProvider(), parentRun.getModel(), parentRun.getToolMode(),
                parentRun.getProviderConnectionId(), parentRun.getConnectionRevision(), null, requestId,
                task, "[]", List.of(), false, Message.VISIBILITY_USER, null,
                null, null);
        ChatRun childRun = created.run();
        childRun.setWaitingOnRunId(parentRun.getId().toString());
        // The waiting tool-call column is a 36-char uuid string, and settlement only compares it for
        // equality with the anchor — derive a stable uuid from the idempotency key instead of storing
        // the (longer) key itself. Stable: a replay recomputes the same value.
        childRun.setWaitingToolCallId(
                java.util.UUID.nameUUIDFromBytes(idempotencyKey.getBytes(java.nio.charset.StandardCharsets.UTF_8))
                        .toString());
        chatRunRepository.save(childRun);
        publishSpawnedHint(parentSession.getId().toString(), childSession.getId().toString(),
                childRun.getId().toString());

        com.fasterxml.jackson.databind.node.ObjectNode detail = objectMapper.createObjectNode();
        detail.put("authorizationAction", "SPAWN_AGENT");
        detail.put("parentSessionId", parentSession.getId().toString());
        detail.put("parentRunId", parentRun.getId().toString());
        detail.put("childSessionId", childSession.getId().toString());
        detail.put("childRunId", childRun.getId().toString());
        detail.put("agentPrincipalId", agentPrincipalId);
        if (authorization.approvalGrantId() != null) {
            detail.put("approvalRequestId", authorization.approvalGrantId());
        }
        auditLogger.recordDurableChange(parentRun.getUserId(), parentRun.getWorkspaceId(),
                "agent_delegation_created", "chat_session", childSession.getId().toString(), detail.toString());

        return new SpawnResult(childSession.getId().toString(), childRun.getId().toString(),
                agentPrincipalId, parentRun.getWorkspaceId());
    }

    /** PLAN-0678 T2.2: the one refusal for "parent has no agent principal". */
    private static CpApiException parentPrincipalMissing() {
        return new CpApiException(HttpStatus.CONFLICT, "SPAWN_PARENT_PRINCIPAL_MISSING",
                "Parent Session has no agent principal; spawn would persist a NULL-principal run");
    }

    /**
     * task-21 / F1：spawn 创建后把「父会话该重读 derived-state」这件事 hint 出去（失败不影响提交）。
     * 发送端缺席 / 发送失败都只是少一条 best-effort 提示，见 {@link DerivedStateHintPublisher}。
     */
    private void publishSpawnedHint(String parentSessionId, String childSessionId, String childRunId) {
        if (derivedStateHints != null) {
            derivedStateHints.publishSpawned(parentSessionId, childSessionId, childRunId);
        }
    }

    private LockedSpawnParent lockSpawnParent(String parentRunId,
                                              String expectedParentSessionId,
                                              String expectedUserId,
                                              String expectedWorkspaceId,
                                              Supplier<CpApiException> missingParent) {
        dbLockTimeout.apply();
        UUID parentRunUuid = UUID.fromString(parentRunId);
        ChatRun locator = chatRunRepository.findById(parentRunUuid).orElseThrow(missingParent);
        UUID parentSessionUuid = UUID.fromString(locator.getSessionId());

        Session parentSession = sessionRepository.findByIdForUpdate(parentSessionUuid)
                .orElseThrow(missingParent);
        entityManager.refresh(parentSession);

        ChatRun parentRun = chatRunRepository.findByIdForUpdate(parentRunUuid).orElseThrow(missingParent);
        entityManager.refresh(parentRun);
        if (!parentSessionUuid.equals(parentSession.getId())
                || !parentSessionUuid.equals(UUID.fromString(parentRun.getSessionId()))) {
            throw missingParent.get();
        }
        if (parentSession.isArchived()
                || !parentSession.getUserId().equals(parentRun.getUserId())
                || !parentSession.getWorkspaceId().equals(parentRun.getWorkspaceId())
                || (expectedParentSessionId != null
                        && !parentSessionUuid.toString().equals(expectedParentSessionId))
                || (expectedUserId != null && !expectedUserId.equals(parentRun.getUserId()))
                || (expectedWorkspaceId != null && !expectedWorkspaceId.equals(parentRun.getWorkspaceId()))) {
            throw spawnProvenanceConflict("Spawn parent Session and Run do not match the request");
        }
        return new LockedSpawnParent(parentSession, parentRun);
    }

    private SpawnArguments deriveSpawnArguments(String argumentsPreview) {
        if (argumentsPreview == null || argumentsPreview.isBlank()
                || argumentsPreview.length() >= MAX_SPAWN_ARGUMENTS_PREVIEW_LENGTH) {
            throw invalidSpawnArguments();
        }
        try {
            JsonNode args = objectMapper.reader()
                    .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .readTree(argumentsPreview);
            if (args == null || !args.isObject()) {
                throw invalidSpawnArguments();
            }
            JsonNode prompt = args.get("prompt");
            JsonNode target = args.get("agentPrincipalId");
            boolean envelope = false;
            if (prompt == null && args.has("params")) {
                // BL-220 read-side tolerance: 旧行可能是整条 JSON-RPC 信封 —— CP MCP 代理侧
                // （McpProxyController 的 gate 写入）曾把 raw body 写进 preview，与 Agent 事件侧
                // 的纯参数双形状并存，导致本方法只认纯参数、预算闸永远到不了（0649 真栈实证）。
                // 写侧已统一为纯参数；这里再容忍一层，防第三方路径再写信封。信封必须真是
                // tools/call 且 params.arguments 是对象，method 不符即拒绝。
                JsonNode params = args.get("params");
                if (params != null && params.isObject()
                        && "tools/call".equals(args.path("method").asText(""))) {
                    JsonNode envelopeArguments = params.get("arguments");
                    if (envelopeArguments != null && envelopeArguments.isObject()) {
                        prompt = envelopeArguments.get("prompt");
                        target = envelopeArguments.get("agentPrincipalId");
                        envelope = prompt != null;
                    }
                }
            }
            // 纯参数形态只接受 prompt 与可选的 agentPrincipalId（显式目标）。
            if (prompt == null || !prompt.isTextual() || prompt.textValue().isBlank()
                    || (!envelope && !spawnArgumentKeys(args))) {
                throw invalidSpawnArguments();
            }
            return new SpawnArguments(prompt.textValue(), spawnTargetPrincipalId(target));
        } catch (JsonProcessingException e) {
            logger.warn("[LIFECYCLE] service=cp event=spawn_arguments_rejected failureType={}",
                    e.getClass().getSimpleName());
            throw invalidSpawnArguments();
        }
    }

    private static boolean spawnArgumentKeys(JsonNode args) {
        var fields = args.fieldNames();
        while (fields.hasNext()) {
            String key = fields.next();
            if (!"prompt".equals(key) && !"agentPrincipalId".equals(key)) {
                return false;
            }
        }
        return true;
    }

    /** Normalizes the optional explicit target; a malformed value is rejected, never dropped. */
    private static String spawnTargetPrincipalId(JsonNode target) {
        if (target == null) {
            return null;
        }
        if (!target.isTextual() || target.textValue().isBlank()) {
            throw invalidSpawnArguments();
        }
        try {
            return UUID.fromString(target.textValue().trim()).toString();
        } catch (IllegalArgumentException invalid) {
            throw invalidSpawnArguments();
        }
    }

    private String createSpawnAuthorizationBody(SpawnArguments arguments) {
        com.fasterxml.jackson.databind.node.ObjectNode body = objectMapper.createObjectNode();
        body.put("jsonrpc", "2.0");
        body.put("method", "tools/call");
        body.put("id", 1);
        com.fasterxml.jackson.databind.node.ObjectNode params = body.putObject("params");
        params.put("name", SPAWN_TOOL_NAME);
        com.fasterxml.jackson.databind.node.ObjectNode spawnArguments = params.putObject("arguments");
        spawnArguments.put("prompt", arguments.prompt());
        if (arguments.targetAgentPrincipalId() != null) {
            spawnArguments.put("agentPrincipalId", arguments.targetAgentPrincipalId());
        }
        return body.toString();
    }

    private String createSpawnAuthorizationBody(String content) {
        return createSpawnAuthorizationBody(new SpawnArguments(content, null));
    }

    private static String childAgentPrincipalIdFor(SpawnArguments arguments, ChatRun parentRun) {
        return arguments.targetAgentPrincipalId() != null
                ? arguments.targetAgentPrincipalId()
                : uuidStr(parentRun.getAgentPrincipalId());
    }

    /**
     * PLAN-0464 T2.1: resolves the durable spawn tool call from the execution
     * domain. A tool call that exists under another parent run is a cross-parent
     * reference (403); a tool call that does not exist at all is missing (404).
     * PLAN-0470 (decision #16): the read goes through the MCP owner service —
     * a bounded provenance view, never the invocation repository/entity.
     */
    private McpInvocationService.SpawnInvocationView requireSpawnInvocation(String parentRunId, String toolCallId) {
        return mcpInvocationService
                .findSpawnInvocation(parentRunId, toolCallId)
                .orElseGet(() -> rejectUnmatchedSpawnInvocation(toolCallId));
    }

    private McpInvocationService.SpawnInvocationView rejectUnmatchedSpawnInvocation(String toolCallId) {
        if (mcpInvocationService.existsAgentInvocation(toolCallId)) {
            throw agentSpawnForbidden("Durable invocation belongs to a different parent run");
        }
        throw new CpApiException(HttpStatus.NOT_FOUND, "SPAWN_EVENT_NOT_FOUND", "Spawn item not found");
    }

    /** PLAN-0464 T2.1: invocation-side equivalent of the retired item check. */
    private void validateSpawnInvocation(String parentRunId, McpInvocationService.SpawnInvocationView invocation) {
        if (!parentRunId.equals(invocation.runId())
                || !McpInvocation.SOURCE_AGENT.equals(invocation.source())
                || !SPAWN_TOOL_NAME.equals(invocation.toolName())) {
            throw agentSpawnForbidden(
                    "Durable invocation is not an agent spawn_agent tool call of this parent run");
        }
    }

    private void requireWorkspaceSpawn(ChatRun parentRun, Session parentSession) {
        if (!"workspace".equals(parentRun.getToolMode())) {
            throw agentSpawnForbidden("spawn_agent is available only to workspace-mode runs");
        }
    }

    private static CpApiException invalidSpawnArguments() {
        return new CpApiException(HttpStatus.BAD_REQUEST, ToolRefusalCodes.SPAWN_ARGUMENTS_INVALID,
                "Durable spawn arguments must be a complete prompt-only object below the preview limit");
    }

    private static CpApiException agentSpawnForbidden(String detail) {
        return new CpApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", detail);
    }

    /**
     * PLAN-0407 T2.5：spawn 准入门。调用方必须已持 parent Run 行锁
     * （{@link ChatRunRepository#findByIdForUpdate}）——与 cancel 的条件更新在同一行
     * 序列化：cancel 先认领则此处拒绝，spawn 先提交则 cancel 的传播看到已提交 child。
     * 只放行在途且未被认领的状态；幂等 replay 在本门之前返回。
     */
    private static void requireActiveParentRunForSpawn(ChatRun parentRun) {
        if (!ChatRunRepository.ACTIVE_LEASE_STATUSES.contains(parentRun.getStatus())) {
            throw new CpApiException(HttpStatus.CONFLICT, "SPAWN_PARENT_RUN_NOT_ACTIVE",
                    "Parent run no longer accepts spawn: " + parentRun.getStatus());
        }
    }

    private Submission persist(String origin, String runId, String sessionId, String userId, String workspaceId,
                               String requestedBranchId, String idempotencyKey, String requestHash,
                                String provider, String model,
                                String toolMode, String providerConnectionId, Long connectionRevision,
                                String leaseOwner, String requestId, String content, String attachmentsJson,
                                List<String> attachmentIds,
                                boolean followUpAdmission, String messageVisibility, String deliveryJson,
                                String preResolvedBranchId, Message preexistingUserMessage) {
        Session session = bindOrValidateAgentSession(sessionId, userId, workspaceId);
        // Resolve the admission responder once: it is both the Run principal stamp and the PRIMARY
        // Agent whose declared model intent feeds runtime resolution (D42-03 step 3).
        SessionParticipantService.Responder admissionResponder = sessionParticipantService.responderFor(
                parseUuidOrNull(sessionId, "run_principal_stamp"), null);
        UUID admissionPrincipalId = admissionResponder != null
                && SessionParticipant.KIND_AGENT.equals(admissionResponder.principalKind())
                ? admissionResponder.principalId() : null;
        var requestSnapshot = apiRequestTemplates.admissionSnapshot(session);
        // PLAN-0642 D42-05/D42-08: the Session's model columns are an OPTIONAL override. A complete
        // bundle wins (the admission revision gate above already validated it); otherwise the model
        // identity is resolved at run time and written to chat_runs only — never back to the Session.
        if (com.cc01cc.p.xihe.cp.service.ApiRequestTemplateService.isModelBindingComplete(session)) {
            provider = session.getModelProvider();
            model = session.getModelName();
            providerConnectionId = session.getProviderConnectionId();
            connectionRevision = session.getConnectionRevision();
        } else {
            ChatModelResolutionService.Resolution resolved = modelResolution.resolve(session,
                    admissionPrincipalId == null ? null : admissionPrincipalId.toString());
            provider = resolved.provider();
            model = resolved.model();
            providerConnectionId = resolved.providerConnectionId();
            connectionRevision = resolved.connectionRevision();
        }
        if (session.getDeleteRequestedAt() != null) {
            throw new CpApiException(HttpStatus.CONFLICT, "SESSION_DELETING",
                    "Session deletion is in progress");
        }
        if (!followUpAdmission && followUpItemRepository.countBySessionIdAndStatusIn(
                sessionId, SessionFollowUpItemRepository.OUTSTANDING_STATUSES) > 0) {
            throw new CpApiException(HttpStatus.CONFLICT, "FOLLOW_UP_QUEUE_NOT_EMPTY",
                    "Follow-up queue must be drained before sending a normal Chat message");
        }
        rejectConcurrentSubmission(sessionId, userId, idempotencyKey);
        String branchId = preResolvedBranchId;
        if (branchId == null || branchId.isBlank()) {
            if (requestedBranchId == null || requestedBranchId.isBlank()) {
                throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "branchId is required");
            }
            // PLAN-0410 T1.3: resolve the explicitly selected durable branch before
            // any Run/Message row is written; a missing path aborts the transaction.
            branchId = branchPathService.resolveVisibility(sessionId, requestedBranchId).currentBranchId();
        }

        ChatRun chatRun = new ChatRun(
                runId, sessionId, userId, workspaceId, idempotencyKey, requestHash,
                provider, model, toolMode, "accepted");
        chatRun.setOrigin(origin);
        chatRun.setBranchId(branchId);
        // PLAN-0414 T1.4: admission fixes one atomic Context Template snapshot
        // from the Session binding; template edits cannot mutate a live Run.
        chatRun.setContextTemplateSnapshot(requestSnapshot);
        // PLAN-0628 M2a (D28-35/D28-39): the skills listing is frozen in the SAME transaction as
        // the template snapshot, so "which template" and "which capability set" belong to one
        // admission. The listing is scoped to the Session's bound Agent principal (the AGENT tier
        // of D28-14) — the same identity this Run's instructions are resolved from at dispatch.
        // A capture failure is recorded inside the document and never blocks the Run.
        // PLAN-0689 A1 (T1.1 / design §3-A): the Run principal is the responder resolved from
        // admission (session_participants PRIMARY), not the Session column — that column is being
        // dropped. A HUMAN PRIMARY can never be stored here: chat_runs.agent_principal_id carries a FK
        // to agent_principals (V92), so it persists NULL and attribution falls back to nothing rather
        // than to a wrong actor (design §2.6). Resolved once so the skills capture and the stamp
        // cannot disagree.
        chatRun.setSkillsSnapshot(freezeSkillsListing(requestSnapshot, admissionPrincipalId, userId, workspaceId));
        // PLAN-0691 T1.6b (design S4 / D-62): freeze the Session's attached plugin catalog in the
        // SAME admission transaction, so an attach/detach that lands while this Run is in flight
        // cannot change its tool face. The capture is plugin-feature-gated and never blocks a Run
        // (it answers {} = "not captured" on the feature-off default or on a capture failure).
        chatRun.setPluginSnapshot(pluginCatalogSnapshots.capture(session.getId()));
        chatRun.setLeaseOwner(leaseOwner);
        chatRun.setLeaseExpiresAt(Instant.now().plus(LEASE_TTL));
        chatRun.setProviderConnectionId(providerConnectionId);
        chatRun.setConnectionRevision(connectionRevision);
        // BL-280: every persisted Run gets its responder stamp here. Before this, only the main
        // submission tried to stamp it (and lost the write to a detached entity); derived paths
        // (follow-up / scheduled / spawn) never did, so chat_runs.agent_principal_id was NULL for them
        // and the dispatch read (memory / skill_catalog components) lost the principal.
        // PLAN-0689 A1: the stamp now comes from the admission responder resolved above — AGENT-only,
        // because a HUMAN responder can never be stored (V92 FK) and NULL is better than a wrong actor.
        // create() still narrows it to the actual asParticipantId responder when the caller passed one
        // (that wire field is deprecated-not-removed: the composer no longer offers the control, but a
        // legacy client that sends it still decides who answers — see ChatController's A2 comment).
        chatRun.setAgentPrincipalId(admissionPrincipalId);
        // PLAN-0464 T1.1: ChatRun is the only admission root. Conflicts are owned
        // by the chat_runs unique indexes; a race that slips past the in-memory
        // and locked pre-checks surfaces on this insert and maps to the same 409.
        try {
            // Assigned @Id without @Version: saveAndFlush() goes through merge(), so the managed
            // instance is the RETURN value — callers below (create(): responder attribution) mutate
            // it and rely on dirty checking. Keeping the detached original silently dropped those
            // updates (PLAN-0669 M1 found it while stamping chat_runs.agent_principal_id).
            chatRun = chatRunRepository.saveAndFlush(chatRun);
        } catch (DataIntegrityViolationException e) {
            throw admissionConflict(e);
        }
        // BL-354: derived runs with a NULL principal stay readable (log-only; see class doc for why
        // this is not a hard failure — continuation NULL is pre-existing accepted semantics).
        RunPrincipalStampDiagnostics.logIfDerivedNull(logger, chatRun);

        Message userMessage = preexistingUserMessage;
        if (userMessage == null) {
            userMessage = new Message(sessionId, MessageRole.USER, content);
            // PLAN-0630 M5b / D3: the wake instruction is model input, not a user-facing turn.
            userMessage.setVisibility(messageVisibility == null ? Message.VISIBILITY_USER : messageVisibility);
            userMessage.setRunId(runId);
            userMessage.setBranchId(branchId);
            userMessage.setAttachments(attachmentsJson);
            // PLAN-0665 D3: the delivery audience is durable on the Message itself (nullable).
            userMessage.setDelivery(deliveryJson);
            messageRepository.save(userMessage);
        } else {
            // task-931: the Message already committed in its own transaction. Admission only
            // binds it to the Run it finally admitted; a rollback leaves the row (and its old
            // failed-run link, when this is a retry of a failed trace) untouched.
            userMessage = messageRepository.findById(userMessage.getId())
                    .orElseThrow(() -> new IllegalStateException("Chat user Message is missing"));
            userMessage.setRunId(runId);
            userMessage.setBranchId(branchId);
            // Dirty checking flushes this bind at commit; no extra save() round-trip.
        }
        // D-1866 (task-24): rule-based naming — the ONE funnel for every first-message origin
        // (user submission / follow-up / scheduled / spawn / delegation), inside the admission
        // transaction that already holds this Session's row lock. A manual rename therefore can
        // never be clobbered: it either committed first (the title is no longer a default ⇒ the
        // deriver skips) or it blocks on this lock and wins right after us. Internal (model-input)
        // messages are skipped — a wake instruction is not a user-facing turn.
        if (Message.VISIBILITY_USER.equals(userMessage.getVisibility())) {
            sessionTitleDeriver.applyToFirstMessage(session, content);
        }
        chatRun.setUserMessageId(userMessage.getId().toString());
        chatRunRepository.save(chatRun);

        // PLAN-0470 (decision #23): Files owns the attachment->Message link;
        // same transaction, no physical deletion, no wire change.
        chatAttachmentService.linkToMessage(attachmentIds, userMessage.getId().toString());

        int claimedNotices = inboxRepository.claimPendingForRun(UUID.fromString(sessionId), UUID.fromString(runId));
        if (claimedNotices > 0) {
            logger.info("[LIFECYCLE] service=cp event=derived_inbox_claimed sessionId={} runId={} count={}",
                    sessionId, runId, claimedNotices);
        }
        return new Submission(chatRun, userMessage);
    }

    /** task-931: what the preflight transaction proved before the Message may be written. */
    private record Preflight(String branchId) {}

    /**
     * task-931 (D-1934 / R65): all *refusal* gates, in their own transaction.
     *
     * <p>This deliberately runs before the independent Message transaction. A refused send (wrong
     * owner, missing/disabled principal, deleting Session, undrained follow-up queue, run cap,
     * invalid branch) must still write nothing — that contract predates R65 and is pinned by
     * existing tests. The gate is repeated inside admission so a race between the two transactions
     * still cannot create a Run.</p>
     */
    private Preflight preflight(String sessionId, String userId, String workspaceId,
                                String requestedBranchId, boolean followUpAdmission,
                                String idempotencyKey) {
        Session session = bindOrValidateAgentSession(sessionId, userId, workspaceId);
        // A template/revision conflict is also a refusal: keep it before the Message write.
        apiRequestTemplates.admissionSnapshot(session);
        if (session.getDeleteRequestedAt() != null) {
            throw new CpApiException(HttpStatus.CONFLICT, "SESSION_DELETING",
                    "Session deletion is in progress");
        }
        if (!followUpAdmission && followUpItemRepository.countBySessionIdAndStatusIn(
                sessionId, SessionFollowUpItemRepository.OUTSTANDING_STATUSES) > 0) {
            throw new CpApiException(HttpStatus.CONFLICT, "FOLLOW_UP_QUEUE_NOT_EMPTY",
                    "Follow-up queue must be drained before sending a normal Chat message");
        }
        rejectConcurrentSubmission(sessionId, userId, idempotencyKey);
        if (requestedBranchId == null || requestedBranchId.isBlank()) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "branchId is required");
        }
        return new Preflight(branchPathService.resolveVisibility(sessionId, requestedBranchId).currentBranchId());
    }

    /**
     * task-931 step 2: the user Message commits on its own, before model resolution or the Run
     * insert. A retry of the immediately preceding failed user Message reuses that row instead of
     * inserting a second copy — "retry" must not duplicate the user's words.
     */
    private Message persistUserMessage(String sessionId, String userId, String workspaceId,
                                       String branchId, String content, String attachmentsJson,
                                       List<String> attachmentIds, String messageVisibility,
                                       String deliveryJson) {
        UUID sessionUuid = UUID.fromString(sessionId);
        Session session = sessionRepository.findByIdForUpdate(sessionUuid)
                .filter(candidate -> userId.equals(candidate.getUserId())
                        && Objects.equals(workspaceId, candidate.getWorkspaceId())
                        && !candidate.isArchived())
                .orElseThrow(ChatSubmissionService::agentSessionForbidden);
        String effectiveVisibility =
                messageVisibility == null ? Message.VISIBILITY_USER : messageVisibility;
        if (Message.VISIBILITY_USER.equals(effectiveVisibility)) {
            Message retryTarget = findFailedRetryTarget(sessionId, branchId, content,
                    attachmentsJson, deliveryJson);
            if (retryTarget != null) {
                chatAttachmentService.linkToMessage(attachmentIds, retryTarget.getId().toString());
                logger.info("[LIFECYCLE] service=cp event=chat_failed_message_reused sessionId={} messageId={}",
                        sessionId, retryTarget.getId());
                return retryTarget;
            }
        }
        Message userMessage = new Message(sessionId, MessageRole.USER, content);
        userMessage.setVisibility(effectiveVisibility);
        userMessage.setBranchId(branchId);
        userMessage.setAttachments(attachmentsJson);
        userMessage.setDelivery(deliveryJson);
        // No run_id yet: the Message is durable even if the Run never becomes admissible. The
        // successful admission (or the failed trace) links it below.
        messageRepository.save(userMessage);
        if (Message.VISIBILITY_USER.equals(effectiveVisibility)) {
            sessionTitleDeriver.applyToFirstMessage(session, content);
        }
        chatAttachmentService.linkToMessage(attachmentIds, userMessage.getId().toString());
        return userMessage;
    }

    /**
     * The newest visible user Message on this branch, when its Run failed. Same content / attachments
     * / delivery ⇒ this send is the retry of that failed send, not a new turn.
     */
    private Message findFailedRetryTarget(String sessionId, String branchId, String content,
                                          String attachmentsJson, String deliveryJson) {
        List<Message> newest = messageRepository.findLatestPage(
                sessionId, org.springframework.data.domain.PageRequest.of(0, 200));
        for (Message candidate : newest) {
            if (!Message.VISIBILITY_USER.equals(candidate.getVisibility())) {
                continue;
            }
            if (!branchId.equals(candidate.getBranchId())) {
                continue;
            }
            if (!Objects.equals(content, candidate.getContent())
                    || !Objects.equals(attachmentsJson, candidate.getAttachments())
                    || !Objects.equals(deliveryJson, candidate.getDelivery())) {
                return null;
            }
            if (candidate.getRunId() == null || candidate.getRunId().isBlank()) {
                return null;
            }
            ChatRun run = chatRunRepository.findById(UUID.fromString(candidate.getRunId())).orElse(null);
            if (run != null && sessionId.equals(run.getSessionId())
                    && "failed".equals(run.getStatus()) && run.getErrorCode() != null) {
                return candidate;
            }
            return null;
        }
        return null;
    }

    /**
     * task-931 step 3b: the admission transaction rolled back. Record the failure as its own
     * terminal Run linked to the already-committed user Message, so the conversation still answers
     * "who sent what, and why it failed" after a reload. A failure here must never replace the
     * original error the caller is about to receive.
     */
    private void recordFailedSubmission(String runId, String sessionId, String userId, String workspaceId,
                                        String branchId, String idempotencyKey, String requestHash,
                                        String provider, String model, String toolMode,
                                        String userMessageId, RuntimeException failure) {
        try {
            inNewTransaction(() -> {
                ChatRun trace = new ChatRun(runId, sessionId, userId, workspaceId,
                        idempotencyKey, requestHash, provider, model, toolMode, "failed");
                trace.setOrigin(ChatRun.ORIGIN_USER_SUBMISSION);
                trace.setBranchId(branchId);
                trace.setUserMessageId(userMessageId);
                trace.setTerminalOutcome("error");
                trace.setTerminalAt(Instant.now());
                trace.setErrorCode(failureCode(failure));
                trace.setErrorDetail(failureDetail(failure));
                chatRunRepository.saveAndFlush(trace);
                Message message = messageRepository.findById(UUID.fromString(userMessageId)).orElse(null);
                if (message != null) {
                    message.setRunId(runId);
                    messageRepository.save(message);
                }
                logger.info("[LIFECYCLE] service=cp event=chat_submission_failed_traced sessionId={} runId={} "
                                + "messageId={} errorCode={}",
                        sessionId, runId, userMessageId, trace.getErrorCode());
                return Boolean.TRUE;
            });
        } catch (RuntimeException traceFailure) {
            logger.error("[LIFECYCLE] service=cp event=chat_submission_failed_trace_write_failed "
                            + "sessionId={} runId={} messageId={} failureType={}",
                    sessionId, runId, userMessageId, traceFailure.getClass().getSimpleName());
        }
    }

    private static String failureCode(RuntimeException failure) {
        if (failure instanceof CpApiException api && api.getCode() != null && !api.getCode().isBlank()) {
            return api.getCode();
        }
        if (failure instanceof DataIntegrityViolationException) {
            return "CHAT_ADMISSION_CONFLICT";
        }
        return "CHAT_SUBMISSION_FAILED";
    }

    private static String failureDetail(RuntimeException failure) {
        String detail = failure.getMessage();
        if (detail == null || detail.isBlank()) {
            detail = failure.getClass().getSimpleName();
        }
        return detail.length() <= 2000 ? detail : detail.substring(0, 2000);
    }

    private <T> T inNewTransaction(Supplier<T> work) {
        return traceTransaction.execute(status -> work.get());
    }

    /**
     * PLAN-0628 M2a: the frozen listing document, or {@code null} when this template carries no
     * enabled listing component (the column then keeps its {@code {}} "not captured" default).
     */
    private com.fasterxml.jackson.databind.JsonNode freezeSkillsListing(
            com.fasterxml.jackson.databind.JsonNode requestSnapshot, UUID principalId,
            String userId, String workspaceId) {
        return skillCatalogSnapshots.capture(requestSnapshot,
                principalId, optionalUuid(userId), optionalUuid(workspaceId));
    }

    /**
     * A malformed identifier leaves the corresponding listing tier out instead of failing the Run:
     * this is a recording step, and admission has already validated the identifiers it cares about.
     */
    private static UUID optionalUuid(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return UUID.fromString(raw);
        } catch (IllegalArgumentException notAnId) {
            return null;
        }
    }

    /** PLAN-0689 A1: the String form of a Run's UUID principal, or {@code null}. */
    private static String uuidStr(UUID value) {
        return value == null ? null : value.toString();
    }

    /** Unique-index admission conflicts are 409s, never 500s (V2 equivalence). */
    private static CpApiException admissionConflict(DataIntegrityViolationException e) {
        String reason = e.getMostSpecificCause() != null
                ? e.getMostSpecificCause().getMessage() : e.getMessage();
        logger.warn("[LIFECYCLE] service=cp event=chat_admission_conflict reason={}", reason);
        if (reason != null && reason.contains("spawn_event_idempotency")) {
            return idempotencyConflict();
        }
        return new CpApiException(HttpStatus.CONFLICT, "CHAT_IN_PROGRESS",
                "Idempotency-Key already has a run for this session");
    }

    /**
     * 锁内准入判定（Session 行锁已由 {@link #bindOrValidateAgentSession} 持有）：
     * 在插入 ChatRun 之前复查幂等键与在途 run 计数。幂等键命中时按 CHAT_IN_PROGRESS
     * 拒绝，让重试方下一次在 controller 层拿到 replay，而不是撞唯一约束 500。
     *
     * <p>PLAN-0645 D45-01：原来的"每会话最多一条非终态 run"（单飞）改成
     * "非终态 run 计数 &lt; cap"（{@link SessionRunConcurrencyGate}）。判定仍在
     * Session 行锁内，因此跨请求/跨实例原子，且不需要 DB 约束（SQL 唯一索引无法表达
     * "≤N"）。{@code cap=1} 逐项复现冻结的单飞行为，即回滚开关。</p>
     *
     * <p>PLAN-0442 的"上一 run 仍在释放租约"检查已删除：它补偿的是 cap=1 下
     * "终态→releaseLease"的毫秒窗口；cap≥2 后它只会把并发重新堵回单飞。</p>
     */
    private void rejectConcurrentSubmission(String sessionId, String userId, String idempotencyKey) {
        if (idempotencyKey != null && chatRunRepository
                .findByUserIdAndSessionIdAndIdempotencyKey(userId, sessionId, idempotencyKey).isPresent()) {
            throw new CpApiException(HttpStatus.CONFLICT, "CHAT_IN_PROGRESS",
                    "Idempotency-Key already has a run for this session");
        }
        runConcurrencyGate.requireSlot(sessionId);
    }

    private Session bindOrValidateAgentSession(String sessionId, String userId, String workspaceId) {
        UUID sessionUuid = UUID.fromString(sessionId);
        dbLockTimeout.apply();
        if (workspaceId == null) {
            // PLAN-0647 D-678/D-686/D-697: a workspace-less (pure-chat) Session.
            // The workspace binding gates below do not apply: there is no workspace to bind to, so
            //   * the ROW's workspace must be NULL (never adopt a workspace Session), and
            //   * the authorization snapshot is EXPECTED to be NULL (D-686: no tool face), which is
            //     explicitly allowed here instead of falling into the "no bound identity" 403;
            //   * no principal/workspace binding is resolved (D-47-04: owner-only, no workspace path).
            // The run row keeps workspace_id = NULL; the PRIMARY participant is the only identity the
            // admission needs (same invariant as the workspace path).
            Session pureChat = sessionRepository.findByIdForUpdate(sessionUuid)
                    .filter(candidate -> userId.equals(candidate.getUserId())
                            && candidate.getWorkspaceId() == null
                            && !candidate.isArchived())
                    .orElseThrow(ChatSubmissionService::agentSessionForbidden);
            entityManager.refresh(pureChat);
            if (pureChat.getDeleteRequestedAt() != null) {
                throw new CpApiException(HttpStatus.CONFLICT, "SESSION_DELETING",
                        "Session is being deleted");
            }
            if (sessionParticipantService.responderFor(sessionUuid, null) == null) {
                throw agentSessionForbidden();
            }
            return pureChat;
        }
        Session session = sessionRepository.findByIdForUpdate(sessionUuid)
                .filter(candidate -> userId.equals(candidate.getUserId())
                        && workspaceId.equals(candidate.getWorkspaceId())
                        && !candidate.isArchived())
                .orElseThrow(ChatSubmissionService::agentSessionForbidden);
        entityManager.refresh(session);
        if (session.getDeleteRequestedAt() != null) {
            throw new CpApiException(HttpStatus.CONFLICT, "SESSION_DELETING",
                    "Session is being deleted");
        }

        // PLAN-0689 A1 (T1.1 / design §3-B): the F6 "bind the principal of a principal-less
        // placeholder on first Chat" path is deleted together with sessions.agent_principal_id (A7).
        // The snapshot column survives (D-54) as the authorization input; a Session still carries no
        // principal, so there is nothing to bind — the run responder comes from session_participants.
        // The sessionUuid local stays (it is still used by the row lock above); no caller can name a
        // run principal any more (A4b/T1.12), so the responder is resolved below, never passed in.

        // PLAN-0689 A7/D-54 (P0-0): the snapshot column survives as the authorization input, so a NULL
        // snapshot means this Session has no bound agent identity — fail closed before resolving it.
        if (session.getAgentPermissionsSnapshot() == null) {
            throw agentSessionForbidden();
        }
        GrantPrincipalPathResolver.AgentPath path;
        try {
            path = principalPathResolver.resolveAgent(userId, workspaceId, sessionId);
        } catch (IllegalArgumentException e) {
            throw agentSessionForbidden();
        }

        try {
            agentPrincipalService.requireActiveWorkspaceBinding(path.principalId().toString(), workspaceId);
        } catch (CpApiException e) {
            // PLAN-0622 V15 (Lead ruling): a disabled principal is a state conflict (409), not a
            // permission problem. Masking it as 403 would tell the caller to ask for access it
            // already has.
            if ("AGENT_PRINCIPAL_DISABLED".equals(e.getCode())) {
                throw e;
            }
            throw agentSessionForbidden();
        }
        return session;
    }

    /**
     * PLAN-0750 / G8 (task-155): the submission-time refusal when the Session has no active Agent
     * principal binding for this Workspace. Carries the dedicated {@code AGENT_PRINCIPAL_MISSING}
     * code (reused from the lease-time refusal — same "no principal" semantics) instead of a bare
     * {@code FORBIDDEN}, so the UI can branch to "bind one in Workspace settings" guidance rather
     * than a generic 403. Detail is the submission-time operator-facing wording.
     */
    private static CpApiException agentSessionForbidden() {
        return new CpApiException(HttpStatus.FORBIDDEN, "AGENT_PRINCIPAL_MISSING",
                "An active Agent principal bound to this Workspace is required");
    }

    private Submission replay(ChatRun run) {
        Message message = messageRepository.findById(UUID.fromString(run.getUserMessageId()))
                .orElseThrow(() -> new IllegalStateException("ChatRun user message is missing"));
        return new Submission(run, message);
    }

    private static void requireUuid(String value, String field) {
        try {
            UUID.fromString(value);
        } catch (RuntimeException e) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", field + " must be a UUID");
        }
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    private static CpApiException spawnProvenanceConflict(String detail) {
        return new CpApiException(HttpStatus.CONFLICT, "SPAWN_PROVENANCE_CONFLICT", detail);
    }

    private static CpApiException idempotencyConflict() {
        return new CpApiException(HttpStatus.CONFLICT, "IDEMPOTENCY_KEY_CONFLICT",
                "Spawn event id was already used for a different request");
    }

    /** PLAN-0464 T1.1: the ChatRun row is the only durable root of a submission. */
    public record Submission(ChatRun run, Message userMessage) {}

    public record SubmissionReplay(String status, String origin, String sessionId, UUID runId,
                                   String providerConnectionId, Long connectionRevision,
                                   String messageId, String terminalOutcome, String errorCode) {}

    public record SpawnResult(String sessionId, String runId, String principalId, String workspaceId) {}

    /** The two durable spawn arguments: the prompt plus the optional explicit target principal. */
    private record SpawnArguments(String prompt, String targetAgentPrincipalId) {}

    public record SpawnInvocation(String parentRunId, String toolCallId, String parentSessionId,
                                  UUID mcpInvocationId, String userId,
                                  String workspaceId, String principalId, String authorizationBody,
                                  String targetAgentPrincipalId) {
        /** Self-spawn shape: no explicit target. */
        public SpawnInvocation(String parentRunId, String toolCallId, String parentSessionId,
                               UUID mcpInvocationId, String userId, String workspaceId,
                               String principalId, String authorizationBody) {
            this(parentRunId, toolCallId, parentSessionId, mcpInvocationId, userId, workspaceId,
                    principalId, authorizationBody, null);
        }

        @Override
        public String toString() {
            return "SpawnInvocation[parentRunId=" + parentRunId + ", toolCallId=" + toolCallId
                    + ", mcpInvocationId=" + mcpInvocationId + "]";
        }
    }

    public record SpawnAuthorization(String authorizationBody, String approvalGrantId, String policySummary) {
        @Override
        public String toString() {
            return "SpawnAuthorization[approvalGrantId=" + approvalGrantId + "]";
        }
    }

    private record LockedSpawnParent(Session session, ChatRun run) {}
}
