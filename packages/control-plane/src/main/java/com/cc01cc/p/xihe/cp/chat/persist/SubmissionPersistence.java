package com.cc01cc.p.xihe.cp.chat.persist;

import com.cc01cc.p.xihe.cp.chat.ChatModelResolutionService;
import com.cc01cc.p.xihe.cp.chat.SessionTitleDeriver;
import com.cc01cc.p.xihe.cp.chat.submit.SubmissionAdmission;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
import com.cc01cc.p.xihe.cp.chat.entity.Message;
import com.cc01cc.p.xihe.cp.chat.entity.MessageRole;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.chat.entity.SessionParticipant;
import com.cc01cc.p.xihe.cp.files.ChatAttachmentService;
import com.cc01cc.p.xihe.cp.plugin.PluginRunCatalogSnapshotService;
import com.cc01cc.p.xihe.cp.chat.repository.ChatRunRepository;
import com.cc01cc.p.xihe.cp.chat.repository.InboxRepository;
import com.cc01cc.p.xihe.cp.chat.repository.MessageRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionFollowUpItemRepository;
import com.cc01cc.p.xihe.cp.provider.service.ApiRequestTemplateService;
import com.cc01cc.p.xihe.cp.chat.service.BranchPathService;
import com.cc01cc.p.xihe.cp.chat.service.SessionGrantService;
import com.cc01cc.p.xihe.cp.chat.service.SessionParticipantService;
import com.cc01cc.p.xihe.cp.skill.SkillCatalogSnapshotService;
import tools.jackson.databind.JsonNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * The admission write path.
 *
 * <p>{@code persist} is the one place a ChatRun, its user Message, the skills/plugin snapshots and
 * the Session title all become durable. The four private helpers it needs live here with it, so the
 * public submission service does not have to keep them alive just for this path.</p>
 *
 * <p>The result is this class's own {@link Persisted}; the caller wraps it into the public
 * {@code ChatSubmissionService.Submission}, which stays where external callers
 * ({@code McpProxyController} and the tests) resolve it by qualified name.</p>
 */
@Component
public class SubmissionPersistence {

    private static final Logger logger = LoggerFactory.getLogger(SubmissionPersistence.class);
    private static final Duration LEASE_TTL = Duration.ofMinutes(10);

    private final ChatRunRepository chatRunRepository;
    private final InboxRepository inboxRepository;
    private final MessageRepository messageRepository;
    private final SessionFollowUpItemRepository followUpItemRepository;
    private final BranchPathService branchPathService;
    private final SessionParticipantService sessionParticipantService;
    private final ChatModelResolutionService modelResolution;
    private final SkillCatalogSnapshotService skillCatalogSnapshots;
    private final PluginRunCatalogSnapshotService pluginCatalogSnapshots;
    private final ChatAttachmentService chatAttachmentService;
    private final SessionTitleDeriver sessionTitleDeriver;
    private final ApiRequestTemplateService apiRequestTemplates;
    private final SubmissionAdmission admission;
    /** DEV-017 §4: freezes the Session configuration, permission path and binding. */
    private final com.cc01cc.p.xihe.cp.chat.RunConfigFreeze runConfigFreeze;
    private final org.springframework.beans.factory.ObjectProvider<SessionGrantService> sessionGrants;

    public SubmissionPersistence(ChatRunRepository chatRunRepository,
                                 InboxRepository inboxRepository,
                                 MessageRepository messageRepository,
                                 SessionFollowUpItemRepository followUpItemRepository,
                                 BranchPathService branchPathService,
                                 SessionParticipantService sessionParticipantService,
                                 ChatModelResolutionService modelResolution,
                                 SkillCatalogSnapshotService skillCatalogSnapshots,
                                 PluginRunCatalogSnapshotService pluginCatalogSnapshots,
                                 ChatAttachmentService chatAttachmentService,
                                 SessionTitleDeriver sessionTitleDeriver,
                                 ApiRequestTemplateService apiRequestTemplates,
                                 SubmissionAdmission admission,
                                 com.cc01cc.p.xihe.cp.chat.RunConfigFreeze runConfigFreeze,
                                 org.springframework.beans.factory.ObjectProvider<SessionGrantService> sessionGrants) {
        this.chatRunRepository = chatRunRepository;
        this.inboxRepository = inboxRepository;
        this.messageRepository = messageRepository;
        this.followUpItemRepository = followUpItemRepository;
        this.branchPathService = branchPathService;
        this.sessionParticipantService = sessionParticipantService;
        this.modelResolution = modelResolution;
        this.skillCatalogSnapshots = skillCatalogSnapshots;
        this.pluginCatalogSnapshots = pluginCatalogSnapshots;
        this.chatAttachmentService = chatAttachmentService;
        this.sessionTitleDeriver = sessionTitleDeriver;
        this.apiRequestTemplates = apiRequestTemplates;
        this.admission = admission;
        this.runConfigFreeze = runConfigFreeze;
        this.sessionGrants = sessionGrants;
    }

    /** The durable facts a successful admission produced. */
    public record Persisted(ChatRun run, Message userMessage) {}

    public Persisted persist(String origin, String runId, String sessionId, String userId, String workspaceId,
                             String requestedBranchId, String idempotencyKey, String requestHash,
                             String provider, String model,
                             String toolMode, String providerConnectionId, Long connectionRevision,
                             String leaseOwner, String requestId, String content, String attachmentsJson,
                             List<String> attachmentIds,
                             String responderParticipantId,
                             boolean followUpAdmission, String messageVisibility, String deliveryJson,
                             String preResolvedBranchId, Message preexistingUserMessage) {
        Session session = admission.bindOrValidateAgentSession(sessionId, userId, workspaceId);
        // Resolve the admission responder once: it is both the Run principal stamp and the default-TO
        // Agent whose declared model intent feeds runtime resolution.
        SessionParticipantService.Responder admissionResponder = sessionParticipantService.responderFor(
                parseUuidOrNull(sessionId, "run_principal_stamp"),
                responderParticipantId == null || responderParticipantId.isBlank()
                        ? null : responderParticipantId);
        UUID admissionPrincipalId = admissionResponder != null
                && SessionParticipant.KIND_AGENT.equals(admissionResponder.principalKind())
                ? admissionResponder.principalId() : null;
        var requestSnapshot = apiRequestTemplates.admissionSnapshot(session);
        // The Session's model columns are an OPTIONAL override. A complete
        // bundle wins (the admission revision gate above already validated it); otherwise the model
        // identity is resolved at run time and written to chat_runs only — never back to the Session.
        if (ApiRequestTemplateService.isModelBindingComplete(session)) {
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
        // The Session grant is the ninth admission fact. Its tool face is
        // derived here (never from the request) and the whole grant is frozen before the Run row.
        SessionGrantService grants = sessionGrants.getIfAvailable();
        if (grants != null) {
            String effectiveWorkspaceId = session.getWorkspaceId();
            toolMode = grants.effectiveToolMode(
                    sessionId, userId, effectiveWorkspaceId, admissionPrincipalId).mode();
            grants.requireAdmissible(sessionId, userId, effectiveWorkspaceId,
                    admissionPrincipalId == null ? null : admissionPrincipalId.toString(),
                    provider, model);
        }
        if (!followUpAdmission && followUpItemRepository.countBySessionIdAndStatusIn(
                sessionId, SessionFollowUpItemRepository.OUTSTANDING_STATUSES) > 0) {
            throw new CpApiException(HttpStatus.CONFLICT, "FOLLOW_UP_QUEUE_NOT_EMPTY",
                    "Follow-up queue must be drained before sending a normal Chat message");
        }
        admission.rejectConcurrentSubmission(sessionId, userId, idempotencyKey);
        String branchId = preResolvedBranchId;
        if (branchId == null || branchId.isBlank()) {
            if (requestedBranchId == null || requestedBranchId.isBlank()) {
                throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "branchId is required");
            }
            // Resolve the explicitly selected durable branch before
            // any Run/Message row is written; a missing path aborts the transaction.
            branchId = branchPathService.resolveVisibility(sessionId, requestedBranchId).currentBranchId();
        }

        ChatRun chatRun = new ChatRun(
                runId, sessionId, userId, workspaceId, idempotencyKey, requestHash,
                provider, model, toolMode, "accepted");
        chatRun.setOrigin(origin);
        chatRun.setBranchId(branchId);
        // Admission fixes one atomic Context Template snapshot
        // from the Session binding; template edits cannot mutate a live Run.
        chatRun.setContextTemplateSnapshot(requestSnapshot);
        // The skills listing is frozen in the SAME transaction as
        // the template snapshot, so "which template" and "which capability set" belong to one
        // admission. The listing is scoped to the Session's bound Agent principal, which is the same
        // identity this Run's instructions are resolved from at dispatch.
        // A capture failure is recorded inside the document and never blocks the Run.
        // the Run principal is the responder resolved from
        // admission (session_participants default TO), not the Session column — that column is being
        // dropped. A HUMAN default responder can never be stored here: chat_runs.agent_principal_id carries a
        // FK to agent_principals, so it persists NULL and attribution falls back to nothing
        // rather than to a wrong actor (design §2.6). Resolved once so the skills capture and the
        // stamp cannot disagree.
        chatRun.setSkillsSnapshot(freezeSkillsListing(requestSnapshot, admissionPrincipalId, userId, workspaceId));
        // Freeze the Session's attached plugin catalog in the
        // SAME admission transaction, so an attach/detach that lands while this Run is in flight
        // cannot change its tool face. The capture is plugin-feature-gated and never blocks a Run
        // (it answers {} = "not captured" on the feature-off default or on a capture failure).
        chatRun.setPluginSnapshot(pluginCatalogSnapshots.capture(session.getId()));
        chatRun.setLeaseOwner(leaseOwner);
        chatRun.setLeaseExpiresAt(Instant.now().plus(LEASE_TTL));
        chatRun.setProviderConnectionId(providerConnectionId);
        chatRun.setConnectionRevision(connectionRevision);
        // DEV-017 §4: freeze the Session configuration, the permission path and the
        // binding fingerprint in the SAME admission transaction that writes the template/skills/
        // plugin captures. `provider`/`model`/`providerConnectionId`/`connectionRevision` above are
        // already the values this Run will actually use (either the validated Session bundle or the
        // runtime resolution), so the fingerprint describes the run, not the Session's current state.
        runConfigFreeze.freeze(chatRun, session, provider, model, providerConnectionId,
                connectionRevision, ApiRequestTemplateService.isModelBindingComplete(session),
                admissionResponder);
        // Every persisted Run gets its responder stamp here, including the derived paths (follow-up /
        // scheduled / spawn), so the dispatch read (memory / skill_catalog components) always has the
        // principal. The stamp comes from the admission responder resolved above — AGENT-only,
        // because a HUMAN responder can never be stored (FK to agent_principals) and NULL is better
        // than a wrong actor. create() still narrows it to the TO-owned responder when the caller
        // passed one.
        chatRun.setAgentPrincipalId(admissionPrincipalId);
        // ChatRun is the only admission root. Conflicts are owned
        // by the chat_runs unique indexes; a race that slips past the in-memory
        // and locked pre-checks surfaces on this insert and maps to the same 409.
        try {
            // Assigned @Id without @Version: saveAndFlush() goes through merge(), so the managed
            // instance is the RETURN value — callers below (create(): responder attribution) mutate
            // it and rely on dirty checking. Keeping the detached original silently dropped those
            // updates, which is why the responder stamp must go through the returned instance.
            chatRun = chatRunRepository.saveAndFlush(chatRun);
        } catch (DataIntegrityViolationException e) {
            throw admissionConflict(e);
        }
        SessionGrantService frozenGrants = sessionGrants.getIfAvailable();
        if (frozenGrants != null) {
            frozenGrants.freezeForRun(runId, sessionId, admissionPrincipalId);
        }
        // The freeze row has a FK to chat_runs, so it lands immediately after the Run
        // insert in the same transaction. ProviderConnection null means the Run has no provider
        // egress to freeze; a connection with no explicit choice resolves the three-layer policy.
        runConfigFreeze.freezeProxy(chatRun, providerConnectionId);
        // The derived-NULL-principal warn stays in the caller (ChatSubmissionService): it is
        // package-private to com.cc01cc.p.xihe.cp.chat, and widening that visibility would only move
        // one log line. Same logger call, same transaction, just one frame up.

        Message userMessage = preexistingUserMessage;
        if (userMessage == null) {
            userMessage = new Message(sessionId, MessageRole.USER, content);
            // The wake instruction is model input, not a user-facing turn.
            userMessage.setVisibility(messageVisibility == null ? Message.VISIBILITY_USER : messageVisibility);
            userMessage.setRunId(runId);
            userMessage.setBranchId(branchId);
            userMessage.setAttachments(attachmentsJson);
            // The delivery audience is durable on the Message itself (nullable).
            userMessage.setDelivery(deliveryJson);
            messageRepository.save(userMessage);
            // ChatAttachmentService resolves the message session through JdbcTemplate. Flush the
            // JPA insert before that cross-ORM read, or the row is invisible until commit.
            messageRepository.flush();
        } else {
            // The Message already committed in its own transaction. Admission only
            // binds it to the Run it finally admitted; a rollback leaves the row (and its old
            // failed-run link, when this is a retry of a failed trace) untouched.
            userMessage = messageRepository.findById(userMessage.getId())
                    .orElseThrow(() -> new IllegalStateException("Chat user Message is missing"));
            userMessage.setRunId(runId);
            userMessage.setBranchId(branchId);
            // Dirty checking flushes this bind at commit; no extra save() round-trip.
        }
        // Rule-based naming — the ONE funnel for every first-message origin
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

        // Files owns the attachment->Message link;
        // same transaction, no physical deletion, no wire change.
        chatAttachmentService.linkToMessage(attachmentIds, userMessage.getId().toString());

        int claimedNotices = inboxRepository.claimPendingForRun(
                UUID.fromString(sessionId), UUID.fromString(runId));
        if (claimedNotices > 0) {
            logger.info("[LIFECYCLE] service=cp event=derived_inbox_claimed sessionId={} runId={} count={}",
                    sessionId, runId, claimedNotices);
        }
        return new Persisted(chatRun, userMessage);
    }

    /**
     * The frozen listing document, or {@code null} when this template carries no
     * enabled listing component (the column then keeps its {@code {}} "not captured" default).
     */
    private JsonNode freezeSkillsListing(JsonNode requestSnapshot, UUID principalId,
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

    /** Unique-index admission conflicts are 409s, never 500s (same outcome as the pre-check). */
    private static CpApiException admissionConflict(DataIntegrityViolationException e) {
        String reason = e.getMostSpecificCause() != null
                ? e.getMostSpecificCause().getMessage() : e.getMessage();
        logger.warn("[LIFECYCLE] service=cp event=chat_admission_conflict reason={}", reason);
        if (reason != null && reason.contains("spawn_event_idempotency")) {
            return new CpApiException(HttpStatus.CONFLICT, "IDEMPOTENCY_KEY_CONFLICT",
                    "Spawn event id was already used for a different request");
        }
        return new CpApiException(HttpStatus.CONFLICT, "CHAT_IN_PROGRESS",
                "Idempotency-Key already has a run for this session");
    }

    /**
     * The one entry {@code ChatSubmissionService} still needs from this cluster: resolve a
     * attribution id without ever failing the terminal path (same rule, same warn, same event key).
     */
    public UUID parseAttributionUuidOrNull(String value, String event) {
        return parseUuidOrNull(value, event);
    }
}
