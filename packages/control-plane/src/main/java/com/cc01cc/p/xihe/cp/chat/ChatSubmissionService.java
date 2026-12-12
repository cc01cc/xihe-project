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

@Service
public class ChatSubmissionService {
    public static final String SPAWN_TOOL_NAME = "spawn_agent";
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
    private final com.cc01cc.p.xihe.cp.files.ChatAttachmentService chatAttachmentService;
    private final ObjectProvider<WakeChainService> wakeChainService;
    private final ToolCallSnapshotService toolCallSnapshotService;
    private final com.cc01cc.p.xihe.cp.skill.SkillCatalogSnapshotService skillCatalogSnapshots;
    private final SessionRunConcurrencyGate runConcurrencyGate;
    private final com.cc01cc.p.xihe.cp.plugin.PluginRunCatalogSnapshotService pluginCatalogSnapshots;
    private final ChatModelResolutionService modelResolution;
    private final com.cc01cc.p.xihe.cp.chat.submit.SubmissionAdmission admission;
    private final com.cc01cc.p.xihe.cp.chat.persist.SubmissionPersistence persistence;
    private final SessionTitleDeriver sessionTitleDeriver;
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
    public ChatModelResolutionService.Resolution resolveEffectiveModelOrNull(
            Session session, String primaryAgentPrincipalId) {
        return modelResolution.resolveOrNull(session, primaryAgentPrincipalId);
    }
    public ChatModelResolutionService.Resolution resolveTargetModelOrNull(
            Session session, String agentPrincipalId) {
        return modelResolution.resolveForTarget(session, agentPrincipalId);
    }
    public Submission create(String runId, String sessionId, String userId, String workspaceId,
            String branchId, String idempotencyKey, String requestHash,
            String provider, String model, String toolMode, String providerConnectionId,
            Long connectionRevision, String leaseOwner, String requestId,
            String content, String attachmentsJson, List<String> attachmentIds,
            String responderParticipantId, String deliveryJson) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            List<UUID> agentPrincipalIds = agentPrincipalIdsForDelivery(sessionId, deliveryJson);
            boolean humanOnlyDelivery = hasHumanOnlyDeliveryAudience(sessionId, deliveryJson);
            if (agentPrincipalIds.isEmpty() && responderParticipantId != null
                    && !responderParticipantId.isBlank()) {
                agentPrincipalIds = responderPrincipalIds(sessionId, responderParticipantId);
            }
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
        List<UUID> audiencePrincipals = agentPrincipalIdsForDelivery(sessionId, deliveryJson);
        if (audiencePrincipals.isEmpty() && responderParticipantId != null
                && !responderParticipantId.isBlank()) {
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
    private Submission clearHumanOnlyAgentStamp(Submission submission, String responderParticipantId,
                                                boolean humanOnlyDelivery) {
        if (humanOnlyDelivery && (responderParticipantId == null || responderParticipantId.isBlank())) {
            submission.run().setAgentPrincipalId(null);
            return submission;
        }
        return submission;
    }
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
    public enum AssistantWriteKind {
        MODEL_RESPONSE(true, true, true),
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
    public String persistAssistantResponse(String sessionId, String runId, String assistantContent,
                                           String reasoningContent) {
        return persistAssistantResponse(sessionId, runId, assistantContent, reasoningContent,
                AssistantWriteKind.MODEL_RESPONSE);
    }
    public String persistAssistantResponse(String sessionId, String runId, String assistantContent,
                                           String reasoningContent, AssistantWriteKind kind) {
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
            List<String> unresolvedMentions = wakeChainService.getObject()
                    .onAssistantContent(sessionId, runId, content);
            patchUnresolvedDelivery(assistantMessage, unresolvedMentions);
        }
        return assistantMessage.getId().toString();
    }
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
        run.setStatus(status);
        chatRunRepository.save(run);
    }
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
        RunPrincipalStampDiagnostics.logIfDerivedNull(logger, persisted.run());
        return new Submission(persisted.run(), persisted.userMessage());
    }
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
    public SpawnResult createDelegation(String parentRunId, String agentPrincipalId, String task,
                                        String idempotencyKey, SpawnAuthorization authorization) {
        return delegationCoordinator.createDelegation(parentRunId, agentPrincipalId, task,
                idempotencyKey, authorization);
    }
    public record Submission(ChatRun run, Message userMessage) {}
    public record SubmissionReplay(String status, String origin, String sessionId, UUID runId,
                                   String providerConnectionId, Long connectionRevision,
                                   String messageId, String terminalOutcome, String errorCode) {}
    public record SpawnResult(String sessionId, String runId, String principalId, String workspaceId) {}
    public record SpawnInvocation(String parentRunId, String toolCallId, String parentSessionId,
                                  UUID mcpInvocationId, String userId,
                                  String workspaceId, String principalId, String authorizationBody,
                                  String targetAgentPrincipalId) {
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
