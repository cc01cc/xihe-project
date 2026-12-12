package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
import com.cc01cc.p.xihe.cp.chat.entity.Message;
import com.cc01cc.p.xihe.cp.chat.entity.SessionParticipant;
import com.cc01cc.p.xihe.cp.chat.service.SessionParticipantService;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** Extracted helpers. */
final class ChatSubmissionServiceSupport {
    private static final Logger logger = LoggerFactory.getLogger(ChatSubmissionService.class);
    private final ChatSubmissionService owner;
    private final ObjectMapper objectMapper;
    private final com.cc01cc.p.xihe.cp.chat.service.SessionParticipantService sessionParticipantService;
    private final com.cc01cc.p.xihe.cp.chat.persist.SubmissionPersistence persistence;

    ChatSubmissionServiceSupport(ChatSubmissionService owner, ObjectMapper objectMapper,
                                 com.cc01cc.p.xihe.cp.chat.service.SessionParticipantService sessionParticipantService,
                                 com.cc01cc.p.xihe.cp.chat.persist.SubmissionPersistence persistence) {
        this.owner = owner;
        this.objectMapper = objectMapper;
        this.sessionParticipantService = sessionParticipantService;
        this.persistence = persistence;
    }
    boolean hasHumanOnlyDeliveryAudience(String sessionId, String deliveryJson) {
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
            ChatSubmissionService.logger.warn("[LIFECYCLE] service=cp event=chat_delivery_human_scan_unreadable "
                    + "sessionId={} reason={}", sessionId,
                    invalidAudience.getClass().getSimpleName());
            return false;
        }
    }
    UUID resolveResponderParticipantId(String sessionId, ChatRun run) {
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
    ChatSubmissionService.Submission persistPublic(String origin, String runId, String sessionId, String userId,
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
        RunPrincipalStampDiagnostics.logIfDerivedNull(ChatSubmissionService.logger, persisted.run());
        return new ChatSubmissionService.Submission(persisted.run(), persisted.userMessage());
    }
}
