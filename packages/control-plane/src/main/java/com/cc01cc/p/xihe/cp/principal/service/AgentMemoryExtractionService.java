package com.cc01cc.p.xihe.cp.principal.service;

import com.cc01cc.p.xihe.cp.chat.service.SessionParticipantService;
import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.principal.entity.AgentMemory;
import com.cc01cc.p.xihe.cp.principal.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.principal.repository.AgentPrincipalRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionRepository;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;

@Service
public class AgentMemoryExtractionService {
    private static final class AgentMemoryRefKinds {
        static final String SESSION = "session";
        static final String RUN = "run";
        static final String TOOL = "tool";
        private AgentMemoryRefKinds() {}
    }
    public enum Source {
        TOOL("tool", AgentMemory.ORIGIN_TOOL, AgentMemoryRefKinds.TOOL),
        SUMMARY("summary", AgentMemory.ORIGIN_PASSIVE_SUMMARY, AgentMemoryRefKinds.SESSION),
        JUDGE("judge", AgentMemory.ORIGIN_PASSIVE_JUDGE, AgentMemoryRefKinds.SESSION);
        private final String wire;
        private final String origin;
        private final String refKind;
        Source(String wire, String origin, String refKind) {
            this.wire = wire;
            this.origin = origin;
            this.refKind = refKind;
        }
        public String wire() {
            return wire;
        }
        String origin() {
            return origin;
        }
        String refKind() {
            return refKind;
        }
        static Source ofWire(String raw) {
            for (Source source : values()) {
                if (source.wire.equals(raw)) {
                    return source;
                }
            }
            throw invalid("unsupported memory extraction source: " + raw);
        }
    }
    public record Candidate(String content, float confidence, String sourceRef,
                            String locator, String excerptHash, List<MemoryWriteService.Ref> refs,
                            String slotKey, boolean conflict) {
        public Candidate {
            refs = refs == null ? List.of() : List.copyOf(refs);
        }
        public static Candidate tool(String content, UUID authzWorkspaceId, UUID principalId,
                                     String sessionId, String runId, float confidence,
                                     String locator, String excerptHash, String slotKey,
                                     boolean conflict) {
            UUID runUuid = uuidOrNull(runId);
            UUID sessionUuid = uuidOrNull(sessionId);
            String refId = runId == null || runId.isBlank() ? sessionId : runId;
            List<MemoryWriteService.Ref> refs = new ArrayList<>();
            if (refId != null && !refId.isBlank()) {
                refs.add(new MemoryWriteService.Ref(AgentMemoryRefKinds.RUN, refId,
                        authzWorkspaceId, sessionUuid, runUuid, locator, excerptHash));
            }
            String sourceRef = runId == null || runId.isBlank()
                    ? "extract.tool:" + sessionId
                    : "extract.tool:" + runId;
            return new Candidate(content, confidence, sourceRef, locator, excerptHash, refs,
                    slotKey, conflict);
        }
        public static Candidate passive(Source source, String content, UUID authzWorkspaceId,
                                        String sessionId, long cursor, float confidence,
                                        String locator, String excerptHash) {
            UUID sessionUuid = uuidOrNull(sessionId);
            List<MemoryWriteService.Ref> refs = sessionUuid == null
                    ? List.of()
                    : List.of(new MemoryWriteService.Ref(source.refKind(), sessionId,
                            authzWorkspaceId, sessionUuid, null, locator, excerptHash));
            return new Candidate(content, confidence,
                    "passive." + source.wire + ":" + sessionId + ":" + cursor,
                    locator, excerptHash, refs, null, false);
        }
    }
    public record ExtractionRequest(Source source, AgentMemoryService.MemoryOwner owner,
                                    UUID authzWorkspaceId, String sessionId, String runId,
                                    long cursor, Candidate candidate, String actorId) {}
    public record ExtractionResult(AgentMemory memory, boolean dedupeHit, boolean skipped,
                                   String skipReason) {
        static ExtractionResult skipped(String reason) {
            return new ExtractionResult(null, false, true, reason);
        }
    }
    public record ExtractionPlan(String source, String sourceRef, String ownerKind, String slotKey,
                                 String contentSha256, boolean dedupeHit, String skipReason) {}
    public static final String EVENT = "agent_memory_extraction";
    public static final String OUTCOME_OK = "ok";
    public static final String OUTCOME_SKIPPED = "skipped";
    public static final String OUTCOME_FAILED = "failed";
    public static final String REASON_CROSS_USER = "cross_user_subject";
    public static final String REASON_EMPTY_CONTENT = "empty_content";
    public static final String REASON_NO_REF = "missing_source_ref";
    public static final String REASON_ALREADY_ACTIVE = "already_active";
    public static final String REASON_NO_SUBJECT = "no_subject";
    public static final String REASON_UNEXPECTED = "unexpected_failure";
    static final float MIN_CONFIDENCE = 0.0f;
    static final float MAX_CONFIDENCE = 1.0f;
    private final AgentMemoryService memoryService;
    private final MemoryWriteService writes;
    private final SessionRepository sessions;
    private final AgentPrincipalRepository principals;
    private final SessionParticipantService participants;
    private final AuditLogger auditLogger;
    private final ObjectMapper objectMapper;
    private final TransactionTemplate transactions;
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    public AgentMemoryExtractionService(AgentMemoryService memoryService, MemoryWriteService writes,
                                   SessionRepository sessions, AgentPrincipalRepository principals,
                                   SessionParticipantService participants, AuditLogger auditLogger,
                                   ObjectMapper objectMapper,
                                   PlatformTransactionManager transactionManager) {
        this.memoryService = memoryService;
        this.writes = writes;
        this.sessions = sessions;
        this.principals = principals;
        this.participants = participants;
        this.auditLogger = auditLogger;
        this.objectMapper = objectMapper;
        this.transactions = new TransactionTemplate(transactionManager);
    }
    @Transactional
    public ExtractionResult extract(ExtractionRequest request) {
        Objects.requireNonNull(request, "request");
        Candidate candidate = request.candidate();
        if (candidate == null) {
            throw invalid("candidate is required");
        }
        AgentMemoryService.MemoryOwner owner =
                MemoryWriteRules.requireOwner(request.owner());
        UUID authzWorkspaceId = request.authzWorkspaceId();
        MemoryWriteRules.requireAuthzContext(owner, authzWorkspaceId);
        if (request.actorId() == null || request.actorId().isBlank()) {
            throw invalid("memory extraction requires the audit actor (the session owner)");
        }
        requireSameOrigin(request.source(), candidate);
        requireConfidence(candidate.confidence());
        String content = MemoryWriteRules.normalizeContent(candidate.content());
        if (content.isEmpty()) {
            throw invalid("memory extraction content must contain a visible character");
        }
        List<MemoryWriteService.Ref> validatedRefs = requireRefs(candidate.refs());
        requireSameOwner(request);
        String sourceRef = MemoryWriteRules.requireSourceRef(candidate.sourceRef());
        String slotKey = MemoryWriteRules.optionalBounded("memory slotKey", candidate.slotKey(),
                AgentMemory.MAX_SLOT_KEY_LENGTH);
        if (candidate.conflict() && slotKey == null) {
            throw invalid("a conflicting candidate requires a slot key");
        }
        if (request.source() == Source.TOOL) {
            if (validatedRefs.isEmpty()) {
                throw invalid("an extracted tool candidate requires at least one source ref");
            }
            return writeTool(request, content, candidate.confidence(), sourceRef, validatedRefs,
                    slotKey);
        }
        boolean existedBefore = writes.findLiveOwnerRow(owner,
                AgentMemoryNormalizer.sha256Hex(content)).isPresent();
        Optional<AgentMemory> written = memoryService.rememberPassive(
                new AgentMemoryService.PassiveWrite(owner, authzWorkspaceId, content,
                        request.source().origin(), sourceRef, request.actorId(), validatedRefs));
        if (written.isEmpty()) {
            return ExtractionResult.skipped(REASON_ALREADY_ACTIVE);
        }
        return new ExtractionResult(written.get(), existedBefore, false, null);
    }
    @Transactional(readOnly = true)
    public ExtractionPlan plan(ExtractionRequest request) {
        Objects.requireNonNull(request, "request");
        Candidate candidate = request.candidate();
        if (candidate == null) {
            throw invalid("candidate is required");
        }
        AgentMemoryService.MemoryOwner owner = MemoryWriteRules.requireOwner(request.owner());
        MemoryWriteRules.requireAuthzContext(owner, request.authzWorkspaceId());
        requireSameOrigin(request.source(), candidate);
        requireConfidence(candidate.confidence());
        requireSameOwner(request);
        String content = MemoryWriteRules.normalizeContent(candidate.content());
        List<MemoryWriteService.Ref> refs = requireRefs(candidate.refs());
        if (request.source() == Source.TOOL && refs.isEmpty()) {
            throw invalid("an extracted tool candidate requires at least one source ref");
        }
        String slotKey = MemoryWriteRules.optionalBounded("memory slotKey", candidate.slotKey(),
                AgentMemory.MAX_SLOT_KEY_LENGTH);
        String hash = AgentMemoryNormalizer.sha256Hex(content);
        boolean hit = writes.findLiveOwnerRow(owner, hash).isPresent();
        return new ExtractionPlan(request.source().wire(), candidate.sourceRef(), owner.ownerKind(),
                slotKey, hash, hit, null);
    }
    public void extractAsync(List<ExtractionRequest> requests) {
        if (requests == null || requests.isEmpty()) {
            return;
        }
        List<ExtractionRequest> batch = List.copyOf(requests);
        try {
            executor.submit(() -> {
                for (ExtractionRequest request : batch) {
                    try {
                        transactions.executeWithoutResult(status -> extract(request));
                    } catch (RuntimeException failure) {
                        logFailure(request, failure);
                    }
                }
            });
        } catch (RejectedExecutionException rejected) {
            logRejected(batch.size());
        }
    }
    private void requireSameOwner(ExtractionRequest request) {
        AgentMemoryService.MemoryOwner owner = request.owner();
        UUID sessionUuid = uuidOrNull(request.sessionId());
        if (sessionUuid == null) {
            if (AgentMemory.OWNER_KIND_USER.equals(owner.ownerKind())) {
                throw crossUser("the user partition requires a session owner");
            }
            return;
        }
        Session session = sessions.findById(sessionUuid).orElseThrow(() -> new CpApiException(
                HttpStatus.NOT_FOUND, "SESSION_NOT_FOUND", "Session not found"));
        UUID sessionOwner = uuidOrNull(session.getUserId());
        if (sessionOwner == null) {
            throw crossUser("the session has no owner; extraction cannot derive a subject");
        }
        UUID sessionWorkspace = uuidOrNull(session.getWorkspaceId());
        if (sessionWorkspace != null && request.authzWorkspaceId() != null
                && !sessionWorkspace.equals(request.authzWorkspaceId())) {
            throw crossUser("the session belongs to another workspace");
        }
        if (AgentMemory.OWNER_KIND_USER.equals(owner.ownerKind())
                && !sessionOwner.equals(owner.userId())) {
            throw crossUser("a user partition may only be extracted from that user's own session");
        }
        if (AgentMemory.OWNER_KIND_AGENT_USER.equals(owner.ownerKind())
                && !sessionOwner.equals(owner.subjectUserId())) {
            throw crossUser("agent_user extraction must name the session owner as its subject");
        }
        if (AgentMemory.OWNER_KIND_AGENT.equals(owner.ownerKind())) {
            UUID primary = participants.responderPrincipalIdFor(sessionUuid, null);
            if (primary != null && !primary.equals(owner.principalId())) {
                throw crossUser("the agent partition must be the session's primary participant");
            }
            AgentPrincipal principal = principals.findById(owner.principalId()).orElseThrow(
                    () -> new CpApiException(HttpStatus.NOT_FOUND, "AGENT_PRINCIPAL_NOT_FOUND",
                            "Agent principal not found"));
            if (principal.getDisabledAt() != null) {
                throw invalid("the agent principal is disabled; extraction is not allowed");
            }
        }
    }
    private static void requireSameOrigin(Source source, Candidate candidate) {
        if (source == null) {
            throw invalid("memory extraction source is required");
        }
        if (candidate.sourceRef() == null || candidate.sourceRef().isBlank()) {
            throw invalid("memory extraction requires a sourceRef");
        }
    }
    private static void requireConfidence(float confidence) {
        if (confidence < MIN_CONFIDENCE || confidence > MAX_CONFIDENCE || Float.isNaN(confidence)) {
            throw invalid("memory extraction confidence must be within 0..1");
        }
    }
    private static List<MemoryWriteService.Ref> requireRefs(List<MemoryWriteService.Ref> refs) {
        if (refs == null) {
            return List.of();
        }
        if (refs.stream().anyMatch(Objects::isNull)) {
            throw invalid("memory extraction refs must not contain null entries");
        }
        return List.copyOf(refs);
    }
    private ExtractionResult writeTool(ExtractionRequest request, String content, float confidence,
                                       String sourceRef, List<MemoryWriteService.Ref> validatedRefs,
                                       String slotKey) {
        String hash = AgentMemoryNormalizer.sha256Hex(content);
        Optional<AgentMemory> existing = writes.findLiveOwnerRow(request.owner(), hash);
        if (existing.isPresent()
                && AgentMemory.STATE_ACTIVE.equals(existing.get().getLifecycleState())) {
            return ExtractionResult.skipped(REASON_ALREADY_ACTIVE);
        }
        AgentMemory stored = writes.remember(new MemoryWriteService.ExplicitWrite(
                request.owner(), request.authzWorkspaceId(), content, AgentMemory.ORIGIN_TOOL,
                sourceRef, false, request.actorId(), List.of(), slotKey,
                request.candidate().conflict()));
        writes.attachRefs(stored, validatedRefs);
        return new ExtractionResult(stored, existing.isPresent(), false, null);
    }
    private void logFailure(ExtractionRequest request, RuntimeException failure) {
        try {
            ObjectNode detail = objectMapper.createObjectNode();
            detail.put("source", request.source() == null ? null : request.source().wire());
            detail.put("sessionId", request.sessionId());
            auditLogger.recordDurableChange(request.actorId(),
                    String.valueOf(request.authzWorkspaceId()), "memory_extraction_failed",
                    AgentMemoryService.RESOURCE_TYPE, request.sessionId() == null
                            ? "unknown" : request.sessionId(), detail.toString());
        } catch (RuntimeException ignored) {
        }
    }
    private void logRejected(int size) {
        try {
            auditLogger.record(null, "memory_extraction", "memory_extraction_rejected",
                    "batch=" + size);
        } catch (RuntimeException ignored) {
        }
    }
    private static CpApiException crossUser(String detail) {
        return new CpApiException(HttpStatus.FORBIDDEN, "MEMORY_CROSS_USER_EXTRACTION", detail);
    }
    private static CpApiException invalid(String detail) {
        return new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", detail);
    }
    private static UUID uuidOrNull(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return UUID.fromString(raw);
        } catch (IllegalArgumentException invalid) {
            return null;
        }
    }
}
