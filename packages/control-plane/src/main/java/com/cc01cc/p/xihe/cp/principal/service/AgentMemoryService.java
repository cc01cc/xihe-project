package com.cc01cc.p.xihe.cp.principal.service;

import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.principal.entity.AgentMemory;
import com.cc01cc.p.xihe.cp.principal.entity.MemoryRef;
import com.cc01cc.p.xihe.cp.principal.repository.AgentMemoryRepository;
import com.cc01cc.p.xihe.cp.principal.repository.MemoryRefRepository;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

@Service
public class AgentMemoryService {
    public static final String AUDIT_CREATED = "memory_created";
    public static final String AUDIT_DEDUPE_HIT = "memory_dedupe_hit";
    public static final String AUDIT_PROMOTED = "memory_promoted";
    public static final String AUDIT_DELETED = "memory_deleted";
    public static final String AUDIT_UPDATED = "memory_updated";
    public static final String AUDIT_INVALIDATED = "memory_invalidated";
    public static final String RESOURCE_TYPE = "agent_memory";
    static final List<String> PIN_CHANNELS =
            List.of(AgentMemory.ORIGIN_UI, AgentMemory.ORIGIN_CLI);
    private final AgentMemoryRepository memories;
    private final MemoryWriteService writes;
    private final MemoryReadService reads;
    private final MemoryRefRepository refs;
    private final AuditLogger auditLogger;
    private final ObjectMapper objectMapper;
    public AgentMemoryService(AgentMemoryRepository memories, MemoryWriteService writes,
                              MemoryReadService reads, MemoryRefRepository refs,
                              AuditLogger auditLogger, ObjectMapper objectMapper) {
        this.memories = memories;
        this.writes = writes;
        this.reads = reads;
        this.refs = refs;
        this.auditLogger = auditLogger;
        this.objectMapper = objectMapper;
    }
    public record MemoryOwner(String ownerKind, UUID userId, UUID principalId, UUID subjectUserId) {
        public static MemoryOwner agent(UUID principalId) {
            return new MemoryOwner(AgentMemory.OWNER_KIND_AGENT, null, principalId, null);
        }
        public static MemoryOwner user(UUID userId) {
            return new MemoryOwner(AgentMemory.OWNER_KIND_USER, userId, null, null);
        }
        public static MemoryOwner agentUser(UUID principalId, UUID subjectUserId) {
            return new MemoryOwner(AgentMemory.OWNER_KIND_AGENT_USER, null, principalId,
                    subjectUserId);
        }
    }
    public record MemoryWrite(MemoryOwner owner, UUID authzWorkspaceId, String content,
                              String origin, String sourceRef, boolean pinned, String actorId,
                              List<MemoryWriteService.Ref> refs, String slotKey,
                              boolean conflict) {
        public MemoryWrite(MemoryOwner owner, UUID authzWorkspaceId, String content, String origin,
                           String sourceRef, boolean pinned, String actorId,
                           List<MemoryWriteService.Ref> refs) {
            this(owner, authzWorkspaceId, content, origin, sourceRef, pinned, actorId, refs,
                    null, false);
        }
        public MemoryWrite(UUID principalId, UUID authzWorkspaceId, String content, String origin,
                           String sourceRef, boolean pinned, String actorId) {
            this(MemoryOwner.agent(principalId), authzWorkspaceId, content, origin, sourceRef,
                    pinned, actorId, List.of(), null, false);
        }
    }
    public record PassiveWrite(MemoryOwner owner, UUID authzWorkspaceId, String content,
                               String origin, String sourceRef, String actorId,
                               List<MemoryWriteService.Ref> refs) {
        public PassiveWrite(UUID principalId, UUID authzWorkspaceId, String content, String origin,
                            String sourceRef, String actorId) {
            this(MemoryOwner.agent(principalId), authzWorkspaceId, content, origin, sourceRef,
                    actorId, List.of());
        }
        public UUID principalId() {
            return owner() == null ? null : owner().principalId();
        }
    }
    @Transactional
    public AgentMemory remember(MemoryWrite write) {
        if (write == null) {
            throw invalid("memory write is required");
        }
        return writes.remember(new MemoryWriteService.ExplicitWrite(write.owner(),
                write.authzWorkspaceId(), write.content(), write.origin(), write.sourceRef(),
                write.pinned(), write.actorId(), write.refs(), write.slotKey(), write.conflict()));
    }
    @Transactional
    public Optional<AgentMemory> rememberPassive(PassiveWrite write) {
        if (write == null) {
            throw invalid("memory passive write is required");
        }
        return writes.rememberPassive(new MemoryWriteService.PassiveWrite(write.owner(),
                write.authzWorkspaceId(), write.content(), write.origin(), write.sourceRef(),
                write.actorId(), write.refs()));
    }
    @Transactional(readOnly = true)
    public boolean passiveAlreadyWritten(UUID principalId, String sourceRef) {
        if (principalId == null) {
            throw invalid("memory subject (principalId) is required");
        }
        return memories.existsByOwnerKindAndPrincipalIdAndSourceRefAndDeletedAtIsNull(
                AgentMemory.OWNER_KIND_AGENT, principalId, requireSourceRef(sourceRef));
    }
    @Transactional
    public void forget(UUID principalId, UUID authzWorkspaceId, UUID memoryId, String actorId) {
        requireAuthzContext(principalId, authzWorkspaceId);
        Objects.requireNonNull(memoryId, "memoryId");
        AgentMemory memory = memories
                .findByIdAndOwnerKindAndPrincipalIdAndDeletedAtIsNull(
                        memoryId, AgentMemory.OWNER_KIND_AGENT, principalId)
                .orElseThrow(() -> new CpApiException(HttpStatus.NOT_FOUND, "MEMORY_NOT_FOUND",
                        "Memory entry not found"));
        memory.setDeletedAt(Instant.now());
        AgentMemory saved = memories.saveAndFlush(memory);
        writes.auditForget(saved, actorId, authzWorkspaceId);
    }
    @Transactional
    public AgentMemory update(MemoryUpdate update) {
        Objects.requireNonNull(update, "update");
        requireAuthzContext(update.principalId(), update.authzWorkspaceId());
        Objects.requireNonNull(update.memoryId(), "memoryId");
        if (update.content() == null && update.pinned() == null) {
            throw invalid("memory update must change content, pinned, or both");
        }
        AgentMemory memory = requireEditable(update.principalId(), update.memoryId());
        if (update.content() != null) {
            String normalized = AgentMemoryNormalizer.normalize(update.content());
            if (normalized.isEmpty()) {
                throw invalid("memory content must contain at least one visible character");
            }
            if (normalized.length() > AgentMemory.MAX_CONTENT_LENGTH) {
                throw new CpApiException(HttpStatus.BAD_REQUEST, "MEMORY_CONTENT_TOO_LONG",
                        "memory content must be at most " + AgentMemory.MAX_CONTENT_LENGTH
                                + " characters after normalisation");
            }
            String hash = AgentMemoryNormalizer.sha256Hex(normalized);
            if (!hash.equals(memory.getContentSha256())) {
                Optional<AgentMemory> collision = writes.findLiveOwnerRow(
                        MemoryOwner.agent(update.principalId()), hash);
                if (collision.isPresent() && !collision.get().getId().equals(memory.getId())) {
                    throw new CpApiException(HttpStatus.CONFLICT, "MEMORY_DUPLICATE",
                            "An identical memory assertion already exists for this agent");
                }
                memory.setContent(normalized);
                memory.setContentSha256(hash);
            }
        }
        if (update.pinned() != null) {
            memory.setPinned(update.pinned());
            memory.setPinnedBy(update.pinned() ? AgentMemory.ORIGIN_UI : null);
        }
        AgentMemory saved = memories.saveAndFlush(memory);
        auditUpdate(saved, update.authzWorkspaceId(), update.actorId());
        return saved;
    }
    public record MemoryUpdate(UUID principalId, UUID authzWorkspaceId, UUID memoryId, String content,
                               Boolean pinned, String actorId) {}
    public record RefInvalidation(String refKind, String refId, UUID sessionId, UUID runId,
                                  String reason) {
        public static RefInvalidation forRef(String refKind, String refId) {
            return new RefInvalidation(refKind, refId, null, null, null);
        }
        public static RefInvalidation forSession(UUID sessionId) {
            return new RefInvalidation(null, null, sessionId, null, null);
        }
        public static RefInvalidation forRun(UUID runId) {
            return new RefInvalidation(null, null, null, runId, null);
        }
        public RefInvalidation withReason(String reason) {
            return new RefInvalidation(refKind, refId, sessionId, runId, reason);
        }
    }
    @Transactional
    public int invalidateReferencedMemories(RefInvalidation invalidation, UUID authzWorkspaceId,
                                            String actorId) {
        return invalidateReferencedMemories(invalidation, null, authzWorkspaceId, actorId);
    }
    @Transactional
    public int invalidateReferencedMemories(RefInvalidation invalidation,
                                            AgentMemoryService.MemoryOwner owner,
                                            UUID authzWorkspaceId, String actorId) {
        Objects.requireNonNull(invalidation, "invalidation");
        if (authzWorkspaceId == null) {
            throw invalid("memory invalidation requires an authorization workspace");
        }
        String actor = requireActor(actorId);
        String reason = optionalBounded("memory invalidation reason", invalidation.reason(), 128);
        Set<UUID> memoryIds = new HashSet<>();
        for (MemoryRef ref : matchingRefs(invalidation)) {
            if (ref.getMemoryId() != null) {
                memoryIds.add(ref.getMemoryId());
            }
        }
        if (memoryIds.isEmpty()) {
            return 0;
        }
        List<AgentMemory> rows = memories.findAllById(memoryIds);
        List<AgentMemory> changed = new ArrayList<>();
        LinkedHashMap<UUID, String> previousStates = new LinkedHashMap<>();
        LinkedHashMap<UUID, Boolean> previousPins = new LinkedHashMap<>();
        for (AgentMemory memory : rows) {
            if (owner != null && !ownedBy(memory, owner)) {
                continue;
            }
            if (memory.getDeletedAt() != null) {
                continue;
            }
            String state = memory.getLifecycleState();
            if (AgentMemory.STATE_INVALIDATED.equals(state)
                    || AgentMemory.STATE_SUPERSEDED.equals(state)) {
                continue;
            }
            previousStates.put(memory.getId(), state);
            previousPins.put(memory.getId(), memory.isPinned());
            memory.setLifecycleState(AgentMemory.STATE_INVALIDATED);
            if (memory.isPinned()) {
                memory.setPinned(false);
                memory.setPinnedBy(null);
            }
            changed.add(memory);
        }
        if (changed.isEmpty()) {
            return 0;
        }
        memories.saveAllAndFlush(changed);
        for (AgentMemory memory : changed) {
            auditInvalidated(memory, previousStates.get(memory.getId()),
                    previousPins.get(memory.getId()), invalidation, reason, authzWorkspaceId, actor);
        }
        return changed.size();
    }
    private static boolean ownedBy(AgentMemory memory, AgentMemoryService.MemoryOwner owner) {
        String kind = owner.ownerKind();
        if (AgentMemory.OWNER_KIND_USER.equals(kind)) {
            return AgentMemory.OWNER_KIND_USER.equals(memory.getOwnerKind())
                    && Objects.equals(memory.getUserId(), owner.userId());
        }
        if (AgentMemory.OWNER_KIND_AGENT.equals(kind)) {
            return AgentMemory.OWNER_KIND_AGENT.equals(memory.getOwnerKind())
                    && Objects.equals(memory.getPrincipalId(), owner.principalId());
        }
        if (AgentMemory.OWNER_KIND_AGENT_USER.equals(kind)) {
            return AgentMemory.OWNER_KIND_AGENT_USER.equals(memory.getOwnerKind())
                    && Objects.equals(memory.getPrincipalId(), owner.principalId())
                    && Objects.equals(memory.getSubjectUserId(), owner.subjectUserId());
        }
        throw invalid("unsupported memory owner kind");
    }
    private List<MemoryRef> matchingRefs(RefInvalidation invalidation) {
        if (invalidation.sessionId() != null) {
            if (invalidation.refKind() != null || invalidation.refId() != null
                    || invalidation.runId() != null) {
                throw invalid("memory invalidation must use exactly one ref coordinate");
            }
            return refs.findBySessionId(invalidation.sessionId());
        }
        if (invalidation.runId() != null) {
            if (invalidation.refKind() != null || invalidation.refId() != null) {
                throw invalid("memory invalidation must use exactly one ref coordinate");
            }
            return refs.findByRunId(invalidation.runId());
        }
        if (invalidation.refKind() == null || invalidation.refId() == null) {
            throw invalid("memory invalidation requires a ref kind and ref id, a session id, or a run id");
        }
        if (!MemoryRef.REF_KINDS.contains(invalidation.refKind())) {
            throw invalid("memory ref kind must be one of " + MemoryRef.REF_KINDS);
        }
        String refId = requireBounded("memory ref id", invalidation.refId(),
                MemoryRef.MAX_REF_ID_LENGTH);
        return refs.findByRefKindAndRefId(invalidation.refKind(), refId);
    }
    private void auditInvalidated(AgentMemory memory, String previousState, boolean pinnedBefore,
                                  RefInvalidation invalidation, String reason,
                                  UUID authzWorkspaceId, String actorId) {
        ObjectNode detail = objectMapper.createObjectNode();
        detail.put("previousState", previousState);
        detail.put("pinnedBefore", pinnedBefore);
        if (invalidation.refKind() != null) {
            detail.put("refKind", invalidation.refKind());
        }
        if (invalidation.refId() != null) {
            detail.put("refId", invalidation.refId());
        }
        if (invalidation.sessionId() != null) {
            detail.put("sessionId", invalidation.sessionId().toString());
        }
        if (invalidation.runId() != null) {
            detail.put("runId", invalidation.runId().toString());
        }
        detail.put("reason", reason == null ? "source_deleted" : reason);
        auditLogger.recordDurableChange(actorId, authzWorkspaceId.toString(), AUDIT_INVALIDATED,
                RESOURCE_TYPE, memory.getId().toString(), detail.toString());
    }
    private AgentMemory requireEditable(UUID principalId, UUID memoryId) {
        AgentMemory memory = memories
                .findByIdAndOwnerKindAndPrincipalIdAndDeletedAtIsNull(
                        memoryId, AgentMemory.OWNER_KIND_AGENT, principalId)
                .orElseThrow(AgentMemoryService::memoryNotFound);
        if (!AgentMemory.STATE_ACTIVE.equals(memory.getLifecycleState())) {
            throw memoryNotFound();
        }
        return memory;
    }
    private static CpApiException memoryNotFound() {
        return new CpApiException(HttpStatus.NOT_FOUND, "MEMORY_NOT_FOUND", "Memory entry not found");
    }
    private void auditUpdate(AgentMemory memory, UUID authzWorkspaceId, String actorId) {
        writes.auditUpdate(memory, actorId, authzWorkspaceId);
    }
    @Transactional(readOnly = true)
    public List<AgentMemory> activeMemories(UUID principalId) {
        return reads.injectableAgentMemories(principalId);
    }
    @Transactional(readOnly = true)
    public List<AgentMemory> listMemories(UUID principalId, MemoryStatus status) {
        if (principalId == null) {
            throw invalid("memory subject (principalId) is required");
        }
        List<AgentMemory> rows = status == MemoryStatus.ACTIVE
                ? memories
                        .findByOwnerKindAndPrincipalIdAndLifecycleStateAndDeletedAtIsNullOrderByPinnedDescUpdatedAtDesc(
                                AgentMemory.OWNER_KIND_AGENT, principalId, AgentMemory.STATE_ACTIVE)
                : memories
                        .findByOwnerKindAndPrincipalIdAndLifecycleStateOrderByPinnedDescUpdatedAtDesc(
                                AgentMemory.OWNER_KIND_AGENT, principalId, AgentMemory.STATE_ACTIVE);
        if (status == MemoryStatus.ALL) {
            return rows;
        }
        if (status == MemoryStatus.ACTIVE) {
            return rows;
        }
        return rows.stream().filter(row -> row.getDeletedAt() != null).toList();
    }
    @Transactional(readOnly = true)
    public Optional<AgentMemory> findOwnerReadableMemory(UUID principalId, UUID memoryId) {
        if (principalId == null || memoryId == null) {
            return Optional.empty();
        }
        return memories.findById(memoryId)
                .filter(memory -> AgentMemory.OWNER_KIND_AGENT_USER.equals(memory.getOwnerKind()))
                .filter(memory -> principalId.equals(memory.getPrincipalId()))
                .filter(memory -> memory.getSubjectUserId() != null)
                .filter(memory -> memory.getDeletedAt() == null)
                .filter(memory -> AgentMemory.STATE_ACTIVE.equals(memory.getLifecycleState()));
    }
    public enum MemoryStatus {
        ACTIVE, RETIRED, ALL
    }
    private static String requireSourceRef(String sourceRef) {
        if (sourceRef == null || sourceRef.isBlank()
                || sourceRef.length() > AgentMemory.MAX_SOURCE_REF_LENGTH) {
            throw invalid("memory sourceRef must be 1.." + AgentMemory.MAX_SOURCE_REF_LENGTH
                    + " characters and is injected by the write channel");
        }
        return sourceRef;
    }
    private static void requireAuthzContext(UUID principalId, UUID authzWorkspaceId) {
        if (principalId == null || authzWorkspaceId == null) {
            throw invalid("memory is subject-scoped; the subject and the authorization workspace "
                    + "are both required");
        }
    }
    private static CpApiException invalid(String detail) {
        return new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", detail);
    }
    private static String requireActor(String actorId) {
        if (actorId == null || actorId.isBlank()) {
            throw invalid("memory invalidation requires an audit actor");
        }
        return actorId;
    }
    private static String requireBounded(String label, String value, int maxLength) {
        if (value == null || value.isBlank() || value.length() > maxLength) {
            throw invalid(label + " must be 1.." + maxLength + " characters");
        }
        return value;
    }
    private static String optionalBounded(String label, String value, int maxLength) {
        if (value == null) {
            return null;
        }
        if (value.isBlank() || value.length() > maxLength) {
            throw invalid(label + " must be 1.." + maxLength + " characters");
        }
        return value;
    }
}
