package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.chat.entity.ChatApproval;
import com.cc01cc.p.xihe.cp.chat.repository.ChatApprovalRepository;
import com.cc01cc.p.xihe.cp.chat.repository.ChatRunRepository;
import com.cc01cc.p.xihe.cp.logging.LogRedactor;
import com.cc01cc.p.xihe.cp.mcp.proxy.ToolCatalogMetadata;
import com.cc01cc.p.xihe.cp.policy.PolicyRevision;
import com.cc01cc.p.xihe.cp.policy.ReusePolicy;
import com.cc01cc.p.xihe.cp.policy.SessionPolicyState;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.SerializationFeature;
import tools.jackson.databind.node.ObjectNode;

/** Gate dedupe, canonical invocation hashing, and grant-reuse enforcement for approvals. */
final class ApprovalGateService {
    private static final Logger logger = LoggerFactory.getLogger(ApprovalService.class);
    private static final int MAX_DETAILS_LENGTH = 512;
    private static final long GATE_DEDUPE_WINDOW_SECONDS = 30;
    private static final int GATE_DEDUPE_MAX_ENTRIES = 4096;
    private static final String HASH_ALGORITHM = "SHA-256";
    private final Map<String, GateDedupeEntry> gateDedupe = new ConcurrentHashMap<>();
    private final ChatApprovalRepository approvalRepository;
    private final ChatRunRepository chatRunRepository;
    private final AuditLogger audit;
    private final PolicyRevision policyRevision;
    private final SessionPolicyState sessionPolicyState;
    private final ObjectMapper objectMapper;
    private final ObjectMapper canonicalMapper;
    private final PendingApprovalRecorder pendingRecorder;
    private final ApprovalQueryService query;

    private record GateDedupeEntry(String requestId, long createdAtMillis, long decidedAtMillis) {
        GateDedupeEntry decided(long atMillis) {
            return new GateDedupeEntry(requestId, createdAtMillis, atMillis);
        }
    }

    ApprovalGateService(ChatApprovalRepository approvalRepository, ChatRunRepository chatRunRepository,
                        AuditLogger audit, PolicyRevision policyRevision,
                        SessionPolicyState sessionPolicyState, ObjectMapper objectMapper,
                        PendingApprovalRecorder pendingRecorder, ApprovalQueryService query) {
        this.approvalRepository = approvalRepository;
        this.chatRunRepository = chatRunRepository;
        this.audit = audit;
        this.policyRevision = policyRevision;
        this.sessionPolicyState = sessionPolicyState;
        this.objectMapper = objectMapper;
        this.canonicalMapper = objectMapper.rebuild()
                .configure(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, true)
                .build();
        this.pendingRecorder = pendingRecorder;
        this.query = query;
    }

    boolean isTerminal(String state) {
        return "approved".equals(state) || "rejected".equals(state) || "expired".equals(state);
    }

    boolean isAwaitingAnswer(ChatApproval approval) {
        return approval != null && ApprovalService.REPLAYABLE_STATES.contains(approval.getState());
    }

    Optional<ApprovalService.GateApprovalOutcome> recordGatePending(String sessionId, String runId,
                                                                     String userId, String workspaceId,
                                                                     String tool, String mcpBody,
                                                                     Instant expiresAt) {
        if (runId == null || runId.isBlank() || sessionId == null || sessionId.isBlank()
                || tool == null || tool.isBlank() || mcpBody == null || mcpBody.isBlank()
                || expiresAt == null) {
            return Optional.empty();
        }
        String canonicalBody = canonicalApprovalBody(tool, mcpBody);
        String argumentsHash = canonicalInvocationHash(tool, canonicalBody);
        String dedupeKey = gateDedupeKey(runId, tool, canonicalBody);
        Optional<GateDedupeEntry> remembered = recentGate(dedupeKey);
        if (remembered.isPresent()) {
            ChatApproval live = approvalRepository.findById(UUID.fromString(remembered.get().requestId()))
                    .filter(candidate -> userId.equals(candidate.getUserId())
                            && workspaceId.equals(candidate.getWorkspaceId()))
                    .orElse(null);
            if (live != null && isAwaitingAnswer(live)) {
                logger.info("[LIFECYCLE] service=cp event=gate_approval_duplicate_suppressed requestId={} "
                                + "runId={} tool={} state={} windowS={}",
                        live.getRequestId(), runId, tool, live.getState(), GATE_DEDUPE_WINDOW_SECONDS);
                return Optional.of(ApprovalService.GateApprovalOutcome.parked(live));
            }
        }
        Optional<ChatApproval> existing = findLivePendingForInvocation(sessionId, tool, argumentsHash);
        boolean reused = existing.isPresent();
        if (!reused) {
            Optional<GateDedupeEntry> deduped = recentlyDecidedGate(dedupeKey);
            if (deduped.isPresent()) {
                ChatApproval decided = approvalRepository.findById(UUID.fromString(deduped.get().requestId()))
                        .filter(row -> userId.equals(row.getUserId())
                                && workspaceId.equals(row.getWorkspaceId()))
                        .orElse(null);
                if (decided != null && isTerminal(decided.getState())) {
                    logger.info("[LIFECYCLE] service=cp event=gate_approval_deduped requestId={} "
                                    + "runId={} tool={} state={} windowS={}",
                            decided.getRequestId(), runId, tool, decided.getState(),
                            GATE_DEDUPE_WINDOW_SECONDS);
                    return Optional.of(ApprovalService.GateApprovalOutcome.deduped(decided));
                }
            }
            Map<String, Object> payload = gatePayload(sessionId, runId, tool, canonicalBody,
                    argumentsHash, expiresAt);
            existing = Optional.of(pendingRecorder.record(payload, sessionId, runId, userId,
                    workspaceId, ChatApproval.ORIGIN_CP_GATE));
            rememberGate(dedupeKey, existing.get().getRequestId().toString(), Instant.now());
        }
        ChatApproval row = existing.get();
        if (isAwaitingAnswer(row)) {
            chatRunRepository.transition(UUID.fromString(runId), List.of("running", "streaming"),
                    "awaiting_approval", null, null, null, 0, 0);
            logger.info("[LIFECYCLE] service=cp event=chat_approval_gate_pending requestId={}"
                            + " sessionId={} runId={} reused={}",
                    row.getRequestId(), sessionId, runId, reused);
            return Optional.of(ApprovalService.GateApprovalOutcome.parked(row));
        }
        logger.info("[LIFECYCLE] service=cp event=chat_approval_gate_answerer_rejected requestId={}"
                        + " sessionId={} runId={} state={}",
                row.getRequestId(), sessionId, runId, row.getState());
        return Optional.of(ApprovalService.GateApprovalOutcome.rejected(row));
    }

    private Map<String, Object> gatePayload(String sessionId, String runId, String tool,
                                            String canonicalBody, String argumentsHash,
                                            Instant expiresAt) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("requestId", UUID.randomUUID().toString());
        payload.put("runId", runId);
        payload.put("sessionId", sessionId);
        payload.put("tool", tool);
        payload.put("action", ToolCatalogMetadata.actionLabel(tool));
        payload.put("details", gateDetailsPreview(tool, canonicalBody));
        payload.put("argumentsHash", argumentsHash);
        payload.put("expiresAt", expiresAt.toString());
        return payload;
    }

    private String gateDetailsPreview(String tool, String mcpBody) {
        try {
            JsonNode arguments = objectMapper.readTree(mcpBody).path("params").path("arguments");
            Map<String, Object> wrapper = new LinkedHashMap<>();
            wrapper.put("tool", tool);
            wrapper.put("arguments", arguments.isMissingNode()
                    ? Map.of() : objectMapper.convertValue(arguments, Object.class));
            String redacted = LogRedactor.redact(objectMapper.writeValueAsString(wrapper));
            return redacted.length() <= MAX_DETAILS_LENGTH
                    ? redacted : redacted.substring(0, MAX_DETAILS_LENGTH);
        } catch (Exception e) {
            logger.warn("[LIFECYCLE] service=cp event=gate_approval_preview_failed tool={}", tool);
            return "{\"tool\":\"" + tool + "\",\"arguments\":\"[REDACTED]\"}";
        }
    }

    Optional<ChatApproval> findLivePendingForInvocation(String sessionId, String tool,
                                                        String argumentsHash) {
        String normalized = ReusePolicy.normalizeArgumentsHash(argumentsHash);
        if (sessionId == null || sessionId.isBlank() || tool == null || tool.isBlank() || normalized == null) {
            return Optional.empty();
        }
        Instant now = Instant.now();
        return approvalRepository
                .findBySessionIdAndToolAndArgumentsHashAndStateInOrderByCreatedAtAsc(
                        sessionId, tool, normalized, ApprovalService.REPLAYABLE_STATES)
                .stream()
                .filter(row -> row.getExpiresAt() != null && row.getExpiresAt().isAfter(now))
                .findFirst();
    }

    boolean consumeApprovedGrant(String requestId, String userId, String workspaceId,
                                 String sessionId, String tool, String mcpBody) {
        UUID requestUuid;
        try {
            requestUuid = UUID.fromString(requestId);
        } catch (IllegalArgumentException e) {
            return false;
        }
        ChatApproval approval = approvalRepository.findById(requestUuid)
                .filter(row -> userId.equals(row.getUserId())
                        && workspaceId.equals(row.getWorkspaceId())
                        && sessionId.equals(row.getSessionId())
                        && tool.equals(row.getTool())
                        && "approved".equals(row.getState())
                        && row.getGrantConsumedAt() == null)
                .orElse(null);
        if (approval == null || !matchesInvocation(approval, tool, mcpBody)) {
            return false;
        }
        if (!consumeStillValid(approval, sessionId, workspaceId)) {
            return false;
        }
        int consumed = approvalRepository.consumeApprovedGrant(
                requestUuid, userId, workspaceId, sessionId, tool, Instant.now());
        if (consumed == 1) {
            audit.record(sessionId, tool, "approval_grant_consumed", requestId);
            logger.info("[LIFECYCLE] service=cp event=approval_grant_consumed requestId={} sessionId={} tool={}",
                    requestId, sessionId, tool);
            return true;
        }
        logger.info("[LIFECYCLE] service=cp event=approval_grant_replay_rejected requestId={} sessionId={} tool={}",
                requestId, sessionId, tool);
        return false;
    }

    private boolean consumeStillValid(ChatApproval approval, String sessionId, String workspaceId) {
        Instant now = Instant.now();
        if (approval.getExpiresAt() == null || !approval.getExpiresAt().isAfter(now)) {
            return rejectGrant(approval, "expired");
        }
        Long rowRevision = approval.getPolicyRevision();
        if (rowRevision == null || rowRevision != policyRevision.current()) {
            return rejectGrant(approval, "policy_revision");
        }
        Integer rowGeneration = approval.getSandboxGeneration();
        Integer currentGeneration = query.sandboxGeneration(workspaceId);
        if (rowGeneration == null || currentGeneration == null || !rowGeneration.equals(currentGeneration)) {
            return rejectGrant(approval, "sandbox_generation");
        }
        if (ReusePolicy.modeRank(approval.getModeAtGrant())
                < ReusePolicy.modeRank(query.sessionMode(sessionId))) {
            return rejectGrant(approval, "mode_rank");
        }
        return true;
    }

    boolean tryReuseSessionGrant(String sessionId, String workspaceId, String tool, String mcpBody) {
        String argumentsHash = canonicalInvocationHash(tool, mcpBody);
        if (argumentsHash == null) {
            return false;
        }
        SessionPolicyState.Grant grant = sessionPolicyState.grantOf(sessionId, tool, argumentsHash)
                .orElse(null);
        if (grant == null) {
            return false;
        }
        if (grant.policyRevision() != policyRevision.current()) {
            return rejectGrant(grant, "policy_revision");
        }
        Integer currentGeneration = query.sandboxGeneration(workspaceId);
        if (currentGeneration == null || grant.sandboxGeneration() != currentGeneration) {
            return rejectGrant(grant, "sandbox_generation");
        }
        if (ReusePolicy.modeRank(grant.modeAtGrant()) < ReusePolicy.modeRank(query.sessionMode(sessionId))) {
            return rejectGrant(grant, "mode_rank");
        }
        audit.record(sessionId, tool, "grant_reused", "scope=session");
        logger.info("[LIFECYCLE] service=cp event=grant_reused scope=session sessionId={} tool={}",
                sessionId, tool);
        return true;
    }

    private boolean rejectGrant(ChatApproval approval, String reason) {
        logger.info("[LIFECYCLE] service=cp event=approval_grant_rejected requestId={} reason={}",
                approval.getRequestId(), reason);
        return false;
    }

    private boolean rejectGrant(SessionPolicyState.Grant grant, String reason) {
        logger.info("[LIFECYCLE] service=cp event=grant_reuse_rejected tool={} reason={}", grant.tool(), reason);
        return false;
    }

    private boolean matchesInvocation(ChatApproval approval, String tool, String mcpBody) {
        String storedHash = approval.getArgumentsHash();
        if (storedHash != null && !storedHash.isBlank()) {
            return matchesArgumentsHash(storedHash, tool, mcpBody);
        }
        return matchesMcpInvocation(approval.getDetails(), tool, mcpBody);
    }

    private boolean matchesArgumentsHash(String storedHash, String tool, String mcpBody) {
        String computed = canonicalInvocationHash(tool, mcpBody);
        if (computed == null || !computed.equals(ReusePolicy.normalizeArgumentsHash(storedHash))) {
            logger.info("[LIFECYCLE] service=cp event=approval_grant_hash_mismatch tool={}", tool);
            return false;
        }
        return true;
    }

    String canonicalInvocationHash(String tool, String mcpBody) {
        if (tool == null || tool.isBlank() || mcpBody == null || mcpBody.isBlank()) {
            return null;
        }
        try {
            JsonNode arguments = objectMapper.readTree(canonicalInvocationBody(tool, mcpBody))
                    .path("params").path("arguments");
            if (arguments.isMissingNode()) {
                logger.warn("[LIFECYCLE] service=cp event=approval_grant_hash_mismatch tool={} reason=missing_arguments", tool);
                return null;
            }
            Map<String, Object> invocation = new LinkedHashMap<>();
            invocation.put("tool", tool);
            invocation.put("arguments", objectMapper.convertValue(arguments, Object.class));
            return "sha256:" + hexSha256(canonicalMapper.writeValueAsString(invocation));
        } catch (Exception e) {
            logger.warn("[LIFECYCLE] service=cp event=approval_grant_payload_invalid tool={} reason={}",
                    tool, e.getMessage());
            return null;
        }
    }

    String canonicalApprovalBody(String tool, String mcpBody) {
        try {
            return canonicalInvocationBody(tool, mcpBody);
        } catch (Exception invalid) {
            return mcpBody;
        }
    }

    private String canonicalInvocationBody(String tool, String mcpBody)
            throws tools.jackson.core.JacksonException {
        if (!ChatSubmissionService.SPAWN_TOOL_NAME.equals(tool)) {
            return mcpBody;
        }
        return SpawnAgents.canonicalApprovalBody(mcpBody, objectMapper, logger);
    }

    private static String hexSha256(String canonical) {
        try {
            byte[] digest = MessageDigest.getInstance(HASH_ALGORITHM)
                    .digest(canonical.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                hex.append(Character.forDigit((b >> 4) & 0xF, 16))
                        .append(Character.forDigit(b & 0xF, 16));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 message digest unavailable", e);
        }
    }

    private boolean matchesMcpInvocation(String details, String tool, String mcpBody) {
        try {
            JsonNode approved = objectMapper.readTree(details);
            JsonNode current = objectMapper.readTree(mcpBody);
            return tool.equals(approved.path("tool").asText())
                    && approved.path("arguments").equals(current.path("params").path("arguments"));
        } catch (Exception e) {
            logger.warn("[LIFECYCLE] service=cp event=approval_grant_payload_invalid tool={} reason={}",
                    tool, e.getMessage());
            return false;
        }
    }

    private String gateDedupeKey(String runId, String tool, String mcpBody) {
        String argumentsHash = canonicalInvocationHash(tool, mcpBody);
        String fingerprint = argumentsHash;
        try {
            JsonNode root = objectMapper.readTree(mcpBody);
            JsonNode arguments = root.path("params").path("arguments");
            if (!arguments.isMissingNode()) {
                JsonNode normalized = normalizeCwd(arguments.deepCopy());
                Map<String, Object> invocation = new LinkedHashMap<>();
                invocation.put("tool", tool);
                invocation.put("arguments", objectMapper.convertValue(normalized, Object.class));
                fingerprint = "sha256:" + hexSha256(canonicalMapper.writeValueAsString(invocation));
            }
        } catch (Exception ignored) {
        }
        return runId + "|" + tool + "|" + fingerprint;
    }

    private static JsonNode normalizeCwd(JsonNode arguments) {
        if (!arguments.isObject()) {
            return arguments;
        }
        JsonNode cwd = arguments.get("cwd");
        if (cwd == null || cwd.isNull() || (cwd.isTextual() && cwd.asText().isBlank())
                || (cwd.isTextual() && ".".equals(cwd.asText().trim()))) {
            ((ObjectNode) arguments).put("cwd", ".");
        }
        return arguments;
    }

    private void rememberGate(String key, String requestId, Instant now) {
        pruneGateDedupe(now);
        gateDedupe.put(key, new GateDedupeEntry(requestId, now.toEpochMilli(), 0L));
    }

    private Optional<GateDedupeEntry> recentGate(String key) {
        GateDedupeEntry entry = gateDedupe.get(key);
        if (entry == null) {
            return Optional.empty();
        }
        long reference = entry.decidedAtMillis() > 0 ? entry.decidedAtMillis() : entry.createdAtMillis();
        if (Instant.now().toEpochMilli() - reference > GATE_DEDUPE_WINDOW_SECONDS * 1000L) {
            gateDedupe.remove(key, entry);
            return Optional.empty();
        }
        return Optional.of(entry);
    }

    void markGateDeduped(String requestId) {
        long now = Instant.now().toEpochMilli();
        gateDedupe.replaceAll((key, entry) ->
                entry.requestId().equals(requestId) ? entry.decided(now) : entry);
    }

    private Optional<GateDedupeEntry> recentlyDecidedGate(String key) {
        GateDedupeEntry entry = gateDedupe.get(key);
        if (entry == null) {
            return Optional.empty();
        }
        long reference = entry.decidedAtMillis() > 0 ? entry.decidedAtMillis() : entry.createdAtMillis();
        long ageMillis = Instant.now().toEpochMilli() - reference;
        if (ageMillis > GATE_DEDUPE_WINDOW_SECONDS * 1000L) {
            gateDedupe.remove(key, entry);
            return Optional.empty();
        }
        return entry.decidedAtMillis() > 0 ? Optional.of(entry) : Optional.empty();
    }

    private void pruneGateDedupe(Instant now) {
        if (gateDedupe.size() < GATE_DEDUPE_MAX_ENTRIES) {
            return;
        }
        long cutoff = now.toEpochMilli() - GATE_DEDUPE_WINDOW_SECONDS * 1000L;
        gateDedupe.values().removeIf(entry -> entry.createdAtMillis() < cutoff);
    }
}
