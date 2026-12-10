package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
import com.cc01cc.p.xihe.cp.chat.entity.Message;
import com.cc01cc.p.xihe.cp.chat.entity.MessageRole;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.chat.entity.SessionParticipant;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.context.service.EventStoreService;
import com.cc01cc.p.xihe.cp.policy.GrantPrincipalPathResolver;
import com.cc01cc.p.xihe.cp.chat.repository.ChatRunRepository;
import com.cc01cc.p.xihe.cp.chat.repository.InboxRepository;
import com.cc01cc.p.xihe.cp.chat.repository.MessageRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionFollowUpItemRepository;
import com.cc01cc.p.xihe.cp.chat.service.SessionParticipantService;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.List;
import java.util.Optional;
import java.util.ArrayList;
import java.util.UUID;

/**
 * Atomic Chat submission boundary for ChatRun and user Message.
 * Agent dispatch starts only after this transaction has committed.
 */
@Service
public class ChatSubmissionService {

    public static final String SPAWN_TOOL_NAME = "spawn_agent";

    // task-1232 split cut 4: the spawn/delegation cluster lives in chat/spawn; the five public
    // entry points below forward to it so callers keep the same signatures.
    private final SpawnSubmissionCoordinator spawnCoordinator;
    private final DelegationSubmissionCoordinator delegationCoordinator;
    private static final Logger logger = LoggerFactory.getLogger(ChatSubmissionService.class);

    private final ChatRunRepository chatRunRepository;
    private final InboxRepository inboxRepository;
    private final MessageRepository messageRepository;
    private final SessionFollowUpItemRepository followUpItemRepository;
    private final GrantPrincipalPathResolver principalPathResolver;
    private final ObjectMapper objectMapper;
    private final com.cc01cc.p.xihe.cp.chat.service.SessionParticipantService sessionParticipantService;
    private final EventStoreService eventStoreService;
    // PLAN-0470 (decision #23): the attachment->Message link write is owned
    // by Files (ChatAttachmentService); this service holds no file persistence directly.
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
    // task-1232 split (cp-chat-submission-service): the admission primitives that persist() and
    // preflight() share — row lock, ownership/archive/principal gates, idempotency + slot recheck.
    // One owner so a later split of persist does not have to callback the class being emptied.
    private final com.cc01cc.p.xihe.cp.chat.submit.SubmissionAdmission admission;
    // task-1232 split cut 2: the admission WRITE path (persist + its four private helpers) now
    // lives one directory over; this class keeps only the public Submission record it returns.
    private final com.cc01cc.p.xihe.cp.chat.persist.SubmissionPersistence persistence;
    // D-1866 (task-24): rule-based session naming (no model call) at first user message.
    private final SessionTitleDeriver sessionTitleDeriver;
    // task-1232 split cut 3: the task-931 three-transaction trace (refusal gates → user Message →
    // admission, each REQUIRES_NEW) now lives in chat/submit; it owns its own TransactionTemplate.
    private final com.cc01cc.p.xihe.cp.chat.submit.SubmissionTrace trace;

    public ChatSubmissionService(ChatRunRepository chatRunRepository,
                                 InboxRepository inboxRepository,
                                 MessageRepository messageRepository,
                                 SessionFollowUpItemRepository followUpItemRepository,
                                 GrantPrincipalPathResolver principalPathResolver,
                                 ObjectMapper objectMapper,
                                 EventStoreService eventStoreService,
                                 com.cc01cc.p.xihe.cp.files.ChatAttachmentService chatAttachmentService,
                                 ObjectProvider<WakeChainService> wakeChainService,
                                 ToolCallSnapshotService toolCallSnapshotService,
                                 com.cc01cc.p.xihe.cp.chat.service.SessionParticipantService sessionParticipantService,
                                 com.cc01cc.p.xihe.cp.skill.SkillCatalogSnapshotService skillCatalogSnapshots,
                                 SessionRunConcurrencyGate runConcurrencyGate,
                                 com.cc01cc.p.xihe.cp.plugin.PluginRunCatalogSnapshotService pluginCatalogSnapshots,
                                 ChatModelResolutionService modelResolution,
                                 SessionTitleDeriver sessionTitleDeriver,
                                 com.cc01cc.p.xihe.cp.chat.submit.SubmissionAdmission admission,
                                 com.cc01cc.p.xihe.cp.chat.persist.SubmissionPersistence persistence,
                                 com.cc01cc.p.xihe.cp.chat.submit.SubmissionTrace trace,
                                 SpawnSubmissionCoordinator spawnCoordinator,
                                 DelegationSubmissionCoordinator delegationCoordinator,
                                 PlatformTransactionManager transactionManager) {
        this.chatRunRepository = chatRunRepository;
        this.inboxRepository = inboxRepository;
        this.messageRepository = messageRepository;
        this.followUpItemRepository = followUpItemRepository;
        this.principalPathResolver = principalPathResolver;
        this.objectMapper = objectMapper;
        this.sessionParticipantService = sessionParticipantService;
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
        this.admission = admission;
        this.persistence = persistence;
        this.sessionTitleDeriver = sessionTitleDeriver;
        this.trace = trace;
        this.spawnCoordinator = spawnCoordinator;
        this.delegationCoordinator = delegationCoordinator;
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
            String responderParticipantId) {
        return create(runId, sessionId, userId, workspaceId, branchId, idempotencyKey,
                requestHash, provider, model, toolMode, providerConnectionId, connectionRevision,
                leaseOwner, requestId, content, attachmentsJson, attachmentIds, responderParticipantId, null);
    }

    /**
     * Pre-submit readiness uses the same effective resolution chain as durable admission.
     * {@code null} means no Session binding, no default-TO Agent intent and no workspace/user/instance
     * profile exists; malformed or ambiguous configuration still throws its existing problem.
     */
    public ChatModelResolutionService.Resolution resolveEffectiveModelOrNull(
            Session session, String primaryAgentPrincipalId) {
        return modelResolution.resolveOrNull(session, primaryAgentPrincipalId);
    }

    /** task-2197: one TO target's own model connection, independent of the other targets. */
    public ChatModelResolutionService.Resolution resolveTargetModelOrNull(
            Session session, String agentPrincipalId) {
        return modelResolution.resolveForTarget(session, agentPrincipalId);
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
            String responderParticipantId, String deliveryJson) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            // Callers that already own a transaction (the integration suite's rollback contract,
            // and any future in-process caller) keep the pre-R65 "one transaction" semantics:
            // the Run, the Message and the Inbox claim all roll back together with their caller.
            // The independent trace only applies to the request-thread path, which has no outer
            // transaction to belong to.
            List<UUID> agentPrincipalIds = agentPrincipalIdsForDelivery(sessionId, deliveryJson);
            boolean humanOnlyDelivery = hasHumanOnlyDeliveryAudience(sessionId, deliveryJson);
            if (agentPrincipalIds.isEmpty() && responderParticipantId != null
                    && !responderParticipantId.isBlank()) {
                agentPrincipalIds = responderPrincipalIds(sessionId, responderParticipantId);
            }
            // task-1994 lock order: Session row first, then the principal rows lifecycle disables,
            // then the ChatRun insert (persistPublic re-enters the same Session lock).
            admission.bindOrValidateAgentSession(sessionId, userId, workspaceId);
            trace.lockAndRejectDisabledPrincipals(agentPrincipalIds);
            Submission submission = persistPublic(ChatRun.ORIGIN_USER_SUBMISSION, runId, sessionId, userId,
                    workspaceId, branchId, idempotencyKey, requestHash, provider, model, toolMode,
                    providerConnectionId, connectionRevision, leaseOwner, requestId, content,
                    attachmentsJson, attachmentIds, responderParticipantId, false,
                    Message.VISIBILITY_USER, deliveryJson,
                    null, null);
            return clearHumanOnlyAgentStamp(submission, responderParticipantId, humanOnlyDelivery);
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
        // task-1994: the durable delivery audience decides which Agent principals this send can
        // invoke. A human-only TO and a plain message both resolve to an empty set; an explicit
        // TO/as that names Agents resolves to the same principals the roster gate authorized.
        List<UUID> audiencePrincipals = agentPrincipalIdsForDelivery(sessionId, deliveryJson);
        if (audiencePrincipals.isEmpty() && responderParticipantId != null
                && !responderParticipantId.isBlank()) {
            // The TO-owned responder is also the Agent principal this send may invoke.
            audiencePrincipals = responderPrincipalIds(sessionId, responderParticipantId);
        }
        final List<UUID> agentPrincipalIds = List.copyOf(audiencePrincipals);
        final boolean humanOnlyDelivery = hasHumanOnlyDeliveryAudience(sessionId, deliveryJson);
        com.cc01cc.p.xihe.cp.chat.submit.SubmissionTrace.Preflight preflight = trace.inNewTransaction(() ->
                trace.preflight(sessionId, userId, workspaceId, branchId, false, idempotencyKey,
                        agentPrincipalIds));
        Message userMessage = trace.inNewTransaction(() ->
                trace.persistUserMessage(sessionId, userId, workspaceId, preflight.branchId(),
                        content, attachmentsJson, attachmentIds, Message.VISIBILITY_USER, deliveryJson));

        try {
            return trace.inNewTransaction(() -> {
                // D-2002 / task-1984: preflight ran in its own transaction, so a disable that
                // committed in between must be refused here too — otherwise the Run row lands
                // after the durable disable and only the next read discovers the mismatch.
                // task-1994: this read takes the same principal row lock as
                // AgentLifecycleService.disable(), after the Session row lock and before the Run
                // insert, so the two windows close in one order rather than racing.
                admission.bindOrValidateAgentSession(sessionId, userId, workspaceId);
                trace.lockAndRejectDisabledPrincipals(agentPrincipalIds);
                Submission submission = persistPublic(ChatRun.ORIGIN_USER_SUBMISSION, runId, sessionId, userId,
                        workspaceId, branchId, idempotencyKey, requestHash, provider, model, toolMode,
                        providerConnectionId, connectionRevision, leaseOwner, requestId, content,
                        attachmentsJson, attachmentIds, responderParticipantId, false,
                        Message.VISIBILITY_USER, deliveryJson,
                        preflight.branchId(), userMessage);
                return clearHumanOnlyAgentStamp(submission, responderParticipantId, humanOnlyDelivery);
            });
        } catch (RuntimeException failure) {
            trace.recordFailedSubmission(runId, sessionId, userId, workspaceId, preflight.branchId(),
                    idempotencyKey, requestHash, provider, model, toolMode,
                    userMessage.getId().toString(), failure);
            throw failure;
        }
    }

    /**
     * R1 (PLAN-0623): record who answered. The TO-owned responder wins (already authorized by the
     * controller); otherwise the default-TO participant answers; a Session with neither keeps NULL —
     * the same "never invent a responder" rule the V92 backfill follows.
     *
     * <p>`chat_runs.agent_principal_id` carries a FK to agent_principals (V92), so only an AGENT
     * responder can be recorded here. Persist stamps the admission responder resolved from the same
     * participant id the Run freezes with; this method only clears that stamp for a human-only
     * audience. It must not re-resolve or replace the principal after freeze.</p>
     */
    private Submission clearHumanOnlyAgentStamp(Submission submission, String responderParticipantId,
                                                boolean humanOnlyDelivery) {
        if (humanOnlyDelivery && (responderParticipantId == null || responderParticipantId.isBlank())) {
            submission.run().setAgentPrincipalId(null);
            return submission;
        }
        return submission;
    }

    /**
     * task-1994: the Agent principals named by the Message's durable delivery audience.
     *
     * <p>The delivery JSON is written from the same TO/as values the controller authorized, so this
     * is a projection of the request rather than a second roster decision. A HUMAN participant id
     * resolves to a HUMAN responder and is ignored; an unreadable payload is ignored too (the
     * existing roster gates already ran), so this gate can only add a refusal for an Agent that the
     * caller actually named.</p>
     */
    private List<UUID> agentPrincipalIdsForDelivery(String sessionId, String deliveryJson) {
        if (sessionId == null || sessionId.isBlank()
                || deliveryJson == null || deliveryJson.isBlank()) {
            return List.of();
        }
        try {
            JsonNode delivery = objectMapper.readTree(deliveryJson);
            JsonNode to = delivery == null ? null : delivery.get("to");
            if (to == null || !to.isArray()) {
                return List.of();
            }
            List<UUID> principals = new ArrayList<>();
            for (JsonNode entry : to) {
                if (entry == null || !entry.isTextual() || entry.asText().isBlank()) {
                    continue;
                }
                SessionParticipantService.Responder responder =
                        sessionParticipantService.responderFor(
                                UUID.fromString(sessionId), entry.asText());
                if (responder != null
                        && SessionParticipant.KIND_AGENT.equals(responder.principalKind())
                        && responder.principalId() != null) {
                    principals.add(responder.principalId());
                }
            }
            return List.copyOf(principals);
        } catch (RuntimeException unreadable) {
            logger.warn("[LIFECYCLE] service=cp event=chat_delivery_agent_scan_unreadable "
                    + "sessionId={} reason={}", sessionId,
                    unreadable.getClass().getSimpleName());
            return List.of();
        }
    }

    private List<UUID> responderPrincipalIds(String sessionId, String responderParticipantId) {
        SessionParticipantService.Responder explicit = sessionParticipantService.responderFor(
                UUID.fromString(sessionId), responderParticipantId);
        return explicit != null
                && SessionParticipant.KIND_AGENT.equals(explicit.principalKind())
                && explicit.principalId() != null
                ? List.of(explicit.principalId())
                : List.of();
    }

    private boolean hasHumanOnlyDeliveryAudience(String sessionId, String deliveryJson) {
        if (sessionId == null || sessionId.isBlank()
                || deliveryJson == null || deliveryJson.isBlank()) {
            return false;
        }
        try {
            JsonNode delivery = objectMapper.readTree(deliveryJson);
            JsonNode to = delivery == null ? null : delivery.get("to");
            if (to == null || !to.isArray() || to.isEmpty()) {
                return false;
            }
            UUID sessionUuid = UUID.fromString(sessionId);
            for (JsonNode entry : to) {
                if (entry == null || !entry.isTextual() || entry.asText().isBlank()) {
                    return false;
                }
                SessionParticipantService.Responder responder =
                        sessionParticipantService.responderFor(sessionUuid, entry.asText());
                if (responder == null
                        || !SessionParticipant.KIND_HUMAN.equals(responder.principalKind())) {
                    return false;
                }
            }
            return true;
        } catch (RuntimeException invalidAudience) {
            logger.warn("[LIFECYCLE] service=cp event=chat_delivery_human_scan_unreadable "
                    + "sessionId={} reason={}", sessionId,
                    invalidAudience.getClass().getSimpleName());
            return false;
        }
    }

    /**
     * task-1365/task-1673（用户裁定 2026-11-27 / 2026-11-30）：没有 TO/CC 的发送只落消息，不建 run。
     *
     * <p>复用失败重试同一条 {@link SubmissionTrace#persistUserMessage} 路径：消息单独提交，
     * {@code run_id} 保持 NULL；admission 的拒绝门槛（会话归属、删除中、待处理队列、并发槽、
     * 分支合法）仍在写入前执行，所以被拒的发送依旧零落库。</p>
     */
    @Transactional
    public Message createMessageOnly(String sessionId, String userId, String workspaceId,
                                     String branchId, String idempotencyKey, String requestHash,
                                     String content, String attachmentsJson,
                                     List<String> attachmentIds, String deliveryJson) {
        com.cc01cc.p.xihe.cp.chat.submit.SubmissionTrace.Preflight preflight =
                trace.inNewTransaction(() -> trace.preflight(
                        sessionId, userId, workspaceId, branchId, false, idempotencyKey));
        return trace.inNewTransaction(() -> trace.persistUserMessage(
                sessionId, userId, workspaceId, preflight.branchId(), content, attachmentsJson,
                attachmentIds, Message.VISIBILITY_USER, deliveryJson));
    }

    /** Creates a queue child atomically without treating its own outstanding item as a normal Chat conflict. */
    @Transactional
    public Submission createFollowUp(String runId, String sessionId, String userId, String workspaceId,
                                    String branchId, String idempotencyKey, String requestHash, String provider,
                                    String model, String toolMode, String providerConnectionId,
                                    Long connectionRevision, String leaseOwner, String requestId,
                                    String content, String attachmentsJson, List<String> attachmentIds,
                                    String responderParticipantId) {
        return persistPublic(ChatRun.ORIGIN_USER_SUBMISSION, runId, sessionId, userId, workspaceId,
                branchId, idempotencyKey, requestHash, provider, model, toolMode, providerConnectionId,
                connectionRevision, leaseOwner, requestId, content, attachmentsJson, attachmentIds,
                responderParticipantId, true, Message.VISIBILITY_USER, null,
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
                                      String content, String attachmentsJson, List<String> attachmentIds,
                                      String responderParticipantId) {
        return createScheduled(runId, sessionId, userId, workspaceId, branchId, idempotencyKey, requestHash,
                provider, model, toolMode, providerConnectionId, connectionRevision, leaseOwner, requestId,
                content, attachmentsJson, attachmentIds, responderParticipantId, Message.VISIBILITY_USER);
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
                                      String responderParticipantId, String messageVisibility) {
        return createScheduled(runId, sessionId, userId, workspaceId, branchId, idempotencyKey,
                requestHash, provider, model, toolMode, providerConnectionId, connectionRevision,
                leaseOwner, requestId, content, attachmentsJson, attachmentIds,
                responderParticipantId, messageVisibility,
                null);
    }

    /** D-1980: persist automation provenance in the same transaction as the scheduled run. */
    @Transactional
    public Submission createScheduled(String runId, String sessionId, String userId, String workspaceId,
                                      String branchId, String idempotencyKey, String requestHash, String provider,
                                      String model, String toolMode, String providerConnectionId,
                                      Long connectionRevision, String leaseOwner, String requestId,
                                      String content, String attachmentsJson, List<String> attachmentIds,
                                      String responderParticipantId, String messageVisibility,
                                      ObjectNode triggerContext) {
        Submission submission = persistPublic(ChatRun.ORIGIN_SCHEDULED, runId, sessionId, userId, workspaceId,
                branchId, idempotencyKey, requestHash, provider, model, toolMode, providerConnectionId,
                connectionRevision, leaseOwner, requestId, content, attachmentsJson, attachmentIds,
                responderParticipantId, false, messageVisibility, null,
                null, null);
        if (triggerContext != null) {
            submission.run().setTriggerContext(triggerContext);
            chatRunRepository.save(submission.run());
        }
        return submission;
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
                                                   String responderParticipantId, String messageVisibility) {
        return tryCreateScheduled(runId, sessionId, userId, workspaceId, branchId, idempotencyKey,
                requestHash, provider, model, toolMode, providerConnectionId, connectionRevision,
                leaseOwner, requestId, content, attachmentsJson, attachmentIds,
                responderParticipantId, messageVisibility,
                null);
    }

    /** D-1980: the scheduled-run carrier and its automation provenance share one transaction. */
    @Transactional
    public Optional<Submission> tryCreateScheduled(String runId, String sessionId, String userId,
                                                   String workspaceId, String branchId,
                                                   String idempotencyKey, String requestHash,
                                                   String provider, String model, String toolMode,
                                                   String providerConnectionId, Long connectionRevision,
                                                   String leaseOwner, String requestId, String content,
                                                   String attachmentsJson, List<String> attachmentIds,
                                                   String responderParticipantId,
                                                   String messageVisibility,
                                                   ObjectNode triggerContext) {
        try {
            // Self-invocation on purpose: the annotation is already active on this method, and going
            // through the proxy again would just re-enter the same (REQUIRED) transaction.
            return Optional.of(createScheduled(runId, sessionId, userId, workspaceId, branchId,
                    idempotencyKey, requestHash, provider, model, toolMode, providerConnectionId,
                    connectionRevision, leaseOwner, requestId, content, attachmentsJson, attachmentIds,
                    responderParticipantId, messageVisibility, triggerContext));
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
            } catch (JacksonException malformed) {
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
     * genuinely has no responder. Never guess a default responder here: the attribution feeds a user-visible
     * badge, and a wrong actor is worse than an absent one (review round-01 §2).</p>
     */
    private UUID resolveResponderParticipantId(String sessionId, ChatRun run) {
        UUID principalId = run == null ? null : run.getAgentPrincipalId();
        if (principalId == null) {
            return null;
        }
        return sessionParticipantService
                .participantIdForPrincipal(
                        persistence.parseAttributionUuidOrNull(sessionId, "message_attribution"),
                        principalId)
                .orElse(null);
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

    /**
     * task-1232 split cut 2: the admission write path moved to {@code chat.persist}; this class
     * keeps only its public result type. Wrapping here (rather than changing every caller) is what
     * keeps {@code ChatSubmissionService.Submission} resolvable by qualified name for
     * {@code McpProxyController} and the tests.
     */
    private Submission persistPublic(String origin, String runId, String sessionId, String userId,
                                     String workspaceId, String requestedBranchId, String idempotencyKey,
                                     String requestHash, String provider, String model, String toolMode,
                                     String providerConnectionId, Long connectionRevision, String leaseOwner,
                                     String requestId, String content, String attachmentsJson,
                                     List<String> attachmentIds, String responderParticipantId,
                                     boolean followUpAdmission,
                                     String messageVisibility, String deliveryJson,
                                     String preResolvedBranchId, Message preexistingUserMessage) {
        com.cc01cc.p.xihe.cp.chat.persist.SubmissionPersistence.Persisted persisted =
                persistence.persist(origin, runId, sessionId, userId, workspaceId, requestedBranchId,
                        idempotencyKey, requestHash, provider, model, toolMode, providerConnectionId,
                        connectionRevision, leaseOwner, requestId, content, attachmentsJson,
                        attachmentIds, responderParticipantId, followUpAdmission, messageVisibility, deliveryJson,
                        preResolvedBranchId, preexistingUserMessage);
        // BL-354 (unchanged, moved one frame up): derived runs with a NULL principal stay readable.
        RunPrincipalStampDiagnostics.logIfDerivedNull(logger, persisted.run());
        return new Submission(persisted.run(), persisted.userMessage());
    }

    // ---------------------------------------------------------------------
    // task-1232 split cut 4: spawn / delegation entry points forward to chat/spawn.
    // The records stay here because McpProxyController and the tests resolve them
    // by qualified name (ChatSubmissionService.SpawnResult etc.).
    // ---------------------------------------------------------------------

    @Transactional(readOnly = true)
    public SpawnInvocation prepareSpawnInvocation(String parentRunId, String toolCallId) {
        return spawnCoordinator.prepareSpawnInvocation(parentRunId, toolCallId);
    }

    public void validateSpawnMcpArguments(SpawnInvocation invocation, String mcpBody) {
        spawnCoordinator.validateSpawnMcpArguments(invocation, mcpBody);
    }

    @Transactional
    public SpawnResult createSpawnFromParent(String parentRunId, String toolCallId,
                                            SpawnAuthorization authorization) {
        return spawnCoordinator.createSpawnFromParent(parentRunId, toolCallId, authorization);
    }

    public String delegationAuthorizationBody(String task) {
        return delegationCoordinator.delegationAuthorizationBody(task);
    }

    /* task-1889: the delegation coordinator owns the transaction boundary so the refusal audit
       can be written outside the rolled-back business transaction. */
    public SpawnResult createDelegation(String parentRunId, String agentPrincipalId, String task,
                                        String idempotencyKey, SpawnAuthorization authorization) {
        return delegationCoordinator.createDelegation(parentRunId, agentPrincipalId, task,
                idempotencyKey, authorization);
    }

    /** PLAN-0464 T1.1: the ChatRun row is the only durable root of a submission. */
    public record Submission(ChatRun run, Message userMessage) {}

    public record SubmissionReplay(String status, String origin, String sessionId, UUID runId,
                                   String providerConnectionId, Long connectionRevision,
                                   String messageId, String terminalOutcome, String errorCode) {}

    public record SpawnResult(String sessionId, String runId, String principalId, String workspaceId) {}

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

}
