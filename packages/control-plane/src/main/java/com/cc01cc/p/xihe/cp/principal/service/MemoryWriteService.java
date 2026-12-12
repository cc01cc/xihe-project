package com.cc01cc.p.xihe.cp.principal.service;

import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.principal.entity.AgentMemory;
import com.cc01cc.p.xihe.cp.principal.repository.AgentMemoryRepository;
import jakarta.persistence.EntityManager;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

@Service
public class MemoryWriteService {
    public record Ref(String refKind, String refId, UUID workspaceId, UUID sessionId, UUID runId,
                      String locator, String excerptHash) {
        public static Ref of(String refKind, String refId, UUID workspaceId, UUID sessionId,
                             UUID runId) {
            return new Ref(refKind, refId, workspaceId, sessionId, runId, null, null);
        }
    }
    public record ExplicitWrite(AgentMemoryService.MemoryOwner owner, UUID authzWorkspaceId,
                                String content, String origin, String sourceRef, boolean pinned,
                                String actorId, List<Ref> refs, String slotKey, boolean conflict) {
        public ExplicitWrite(AgentMemoryService.MemoryOwner owner, UUID authzWorkspaceId,
                             String content, String origin, String sourceRef, boolean pinned,
                             String actorId, List<Ref> refs) {
            this(owner, authzWorkspaceId, content, origin, sourceRef, pinned, actorId, refs,
                    null, false);
        }
    }
    public record PassiveWrite(AgentMemoryService.MemoryOwner owner, UUID authzWorkspaceId,
                               String content, String origin, String sourceRef, String actorId,
                               List<Ref> refs) {}
    private final AgentMemoryRepository memories;
    private final MemoryRefWriter refs;
    private final MemorySlotWriter slots;
    private final EntityManager entityManager;
    private final AuditLogger auditLogger;
    private final ObjectMapper objectMapper;
    public MemoryWriteService(AgentMemoryRepository memories, MemoryRefWriter refs,
                              MemorySlotWriter slots,
                              EntityManager entityManager, AuditLogger auditLogger,
                              ObjectMapper objectMapper) {
        this.memories = memories;
        this.refs = refs;
        this.slots = slots;
        this.entityManager = entityManager;
        this.auditLogger = auditLogger;
        this.objectMapper = objectMapper;
    }
    @Transactional
    public AgentMemory remember(ExplicitWrite write) {
        Objects.requireNonNull(write, "write");
        AgentMemoryService.MemoryOwner owner = MemoryWriteRules.requireOwner(write.owner());
        MemoryWriteRules.requireAuthzContext(owner, write.authzWorkspaceId());
        String origin = MemoryWriteRules.requireExplicitOrigin(write.origin());
        String sourceRef = MemoryWriteRules.requireSourceRef(write.sourceRef());
        boolean pinned = write.pinned();
        if (pinned && !AgentMemoryService.PIN_CHANNELS.contains(origin)) {
            throw MemoryWriteRules.invalid("pinned memory can only be set by the ui or cli channel; "
                    + "the agent tool must not pin its own memory");
        }
        List<Ref> validatedRefs = refs.validate(write.refs());
        String normalized = MemoryWriteRules.normalizeContent(write.content());
        String hash = AgentMemoryNormalizer.sha256Hex(normalized);
        String slotKey = MemoryWriteRules.optionalBounded("memory slotKey", write.slotKey(),
                AgentMemory.MAX_SLOT_KEY_LENGTH);
        Optional<AgentMemory> existing = findLiveByOwner(owner, hash);
        if (slotKey != null) {
            return rememberInSlot(write, owner, origin, sourceRef, pinned, validatedRefs,
                    normalized, hash, slotKey, existing);
        }
        if (existing.isPresent()) {
            AgentMemory row = existing.get();
            if (AgentMemory.STATE_CANDIDATE.equals(row.getLifecycleState())) {
                return promote(row, owner, origin, sourceRef, normalized, pinned,
                        write.actorId(), write.authzWorkspaceId(), validatedRefs);
            }
            refs.writeIfAbsent(row, validatedRefs);
            row.setUpdatedAt(Instant.now());
            AgentMemory saved = memories.saveAndFlush(row);
            audit(AgentMemoryService.AUDIT_DEDUPE_HIT, saved, write.actorId(),
                    write.authzWorkspaceId(), origin, sourceRef);
            return saved;
        }
        AgentMemory memory = newMemory(owner);
        memory.setContent(normalized);
        memory.setContentSha256(hash);
        memory.setOrigin(origin);
        memory.setSourceRef(sourceRef);
        memory.setLifecycleState(stateFor(origin, validatedRefs));
        memory.setPinned(pinned);
        if (pinned) {
            memory.setPinnedBy(origin);
        }
        AgentMemory saved = memories.saveAndFlush(memory);
        refs.writeIfAbsent(saved, validatedRefs);
        audit(AgentMemoryService.AUDIT_CREATED, saved, write.actorId(),
                write.authzWorkspaceId(), origin, sourceRef);
        return saved;
    }
    private AgentMemory rememberInSlot(ExplicitWrite write, AgentMemoryService.MemoryOwner owner,
                                       String origin, String sourceRef, boolean pinned,
                                       List<Ref> validatedRefs, String normalized, String hash,
                                       String slotKey, Optional<AgentMemory> existing) {
        List<AgentMemory> slotRows = slots.liveRows(owner, slotKey);
        if (existing.isPresent()) {
            AgentMemory row = existing.get();
            if (row.getSlotKey() != null && !slotKey.equals(row.getSlotKey())) {
                throw MemoryWriteRules.invalid("memory content already occupies another slot");
            }
            boolean multiMember = slotRows.stream()
                    .anyMatch(candidate -> !Objects.equals(candidate.getId(), row.getId()));
            UUID groupId = write.conflict() && multiMember
                    ? slots.joinConflictGroup(slotRows)
                    : slots.supersedeOthers(slotRows, row);
            boolean candidate = AgentMemory.STATE_CANDIDATE.equals(row.getLifecycleState());
            row.setSlotKey(slotKey);
            if (candidate) {
                row.setContent(normalized);
                row.setContentSha256(hash);
                row.setOrigin(origin);
                row.setSourceRef(sourceRef);
                row.setLifecycleState(stateFor(origin, validatedRefs));
                row.setMemoryKind(AgentMemory.MEMORY_KIND_GENERAL);
                row.setInjectable(true);
                row.setPinned(pinned);
                row.setPinnedBy(pinned ? origin : null);
            } else if (pinned) {
                row.setPinned(true);
                row.setPinnedBy(origin);
            }
            row.setConflictGroupId(groupId);
            row.setUpdatedAt(Instant.now());
            AgentMemory saved = memories.saveAndFlush(row);
            refs.writeIfAbsent(saved, validatedRefs);
            audit(candidate ? AgentMemoryService.AUDIT_PROMOTED
                    : AgentMemoryService.AUDIT_DEDUPE_HIT, saved, write.actorId(),
                    write.authzWorkspaceId(), origin, sourceRef);
            return saved;
        }
        AgentMemory memory = newMemory(owner);
        memory.setContent(normalized);
        memory.setContentSha256(hash);
        memory.setOrigin(origin);
        memory.setSourceRef(sourceRef);
        memory.setSlotKey(slotKey);
        memory.setLifecycleState(stateFor(origin, validatedRefs));
        memory.setPinned(pinned);
        if (pinned) {
            memory.setPinnedBy(origin);
        }
        if (write.conflict() && !slotRows.isEmpty()) {
            memory.setConflictGroupId(slots.joinConflictGroup(slotRows));
        } else if (!slotRows.isEmpty()) {
            memory.setSupersedesMemoryId(slotRows.get(0).getId());
            slots.supersedeOthers(slotRows, memory);
            slots.flushSuperseded(slotRows);
        }
        AgentMemory saved = memories.saveAndFlush(memory);
        refs.writeIfAbsent(saved, validatedRefs);
        audit(AgentMemoryService.AUDIT_CREATED, saved, write.actorId(),
                write.authzWorkspaceId(), origin, sourceRef);
        return saved;
    }
    private UUID joinConflictGroup(List<AgentMemory> rows) {
        UUID groupId = rows.stream()
                .map(AgentMemory::getConflictGroupId)
                .filter(Objects::nonNull)
                .findFirst()
                .orElseGet(UUID::randomUUID);
        for (AgentMemory row : rows) {
            if (row.getConflictGroupId() == null) {
                row.setConflictGroupId(groupId);
            }
        }
        if (!rows.isEmpty()) {
            memories.saveAllAndFlush(rows);
        }
        return groupId;
    }
    private UUID supersedeOthers(List<AgentMemory> others, AgentMemory survivor) {
        if (others.isEmpty()) {
            return null;
        }
        supersedeSlot(others);
        memories.saveAllAndFlush(others);
        survivor.setSupersedesMemoryId(others.get(0).getId());
        return null;
    }
    private static void supersedeSlot(List<AgentMemory> rows) {
        for (AgentMemory row : rows) {
            row.setLifecycleState(AgentMemory.STATE_SUPERSEDED);
            if (row.isPinned()) {
                row.setPinned(false);
                row.setPinnedBy(null);
            }
        }
    }
    @Transactional
    public Optional<AgentMemory> rememberPassive(PassiveWrite write) {
        Objects.requireNonNull(write, "write");
        AgentMemoryService.MemoryOwner owner = MemoryWriteRules.requireOwner(write.owner());
        MemoryWriteRules.requireAuthzContext(owner, write.authzWorkspaceId());
        String origin = MemoryWriteRules.requirePassiveOrigin(write.origin());
        String sourceRef = MemoryWriteRules.requireSourceRef(write.sourceRef());
        List<Ref> validatedRefs = refs.validate(write.refs());
        String normalized = MemoryWriteRules.normalizeContent(write.content());
        String hash = AgentMemoryNormalizer.sha256Hex(normalized);
        Optional<AgentMemory> existing = findLiveByOwner(owner, hash);
        if (existing.isPresent()) {
            AgentMemory row = existing.get();
            if (AgentMemory.STATE_ACTIVE.equals(row.getLifecycleState())) {
                return Optional.empty();
            }
            refs.writeIfAbsent(row, validatedRefs);
            row.setUpdatedAt(Instant.now());
            AgentMemory saved = memories.saveAndFlush(row);
            audit(AgentMemoryService.AUDIT_DEDUPE_HIT, saved, write.actorId(),
                    write.authzWorkspaceId(), origin, sourceRef);
            return Optional.of(saved);
        }
        AgentMemory memory = newMemory(owner);
        memory.setContent(normalized);
        memory.setContentSha256(hash);
        memory.setOrigin(origin);
        memory.setSourceRef(sourceRef);
        memory.setLifecycleState(AgentMemory.STATE_CANDIDATE);
        memory.setPinned(false);
        AgentMemory saved = memories.saveAndFlush(memory);
        refs.writeIfAbsent(saved, validatedRefs);
        audit(AgentMemoryService.AUDIT_CREATED, saved, write.actorId(),
                write.authzWorkspaceId(), origin, sourceRef);
        return Optional.of(saved);
    }
    private AgentMemory promote(AgentMemory row, AgentMemoryService.MemoryOwner owner, String origin,
                                String sourceRef, String normalized, boolean pinned, String actorId,
                                UUID authzWorkspaceId, List<Ref> validatedRefs) {
        row.setLifecycleState(stateFor(origin, validatedRefs));
        row.setContent(normalized);
        row.setOrigin(origin);
        row.setSourceRef(sourceRef);
        row.setPinned(pinned);
        row.setPinnedBy(pinned ? origin : null);
        row.setUpdatedAt(Instant.now());
        AgentMemory saved = memories.saveAndFlush(row);
        refs.writeIfAbsent(saved, validatedRefs);
        audit(AgentMemoryService.AUDIT_PROMOTED, saved, actorId, authzWorkspaceId, origin, sourceRef);
        return saved;
    }
    private static String stateFor(String origin, List<Ref> validatedRefs) {
        return AgentMemory.ORIGIN_TOOL.equals(origin) && validatedRefs.isEmpty()
                ? AgentMemory.STATE_CANDIDATE : AgentMemory.STATE_ACTIVE;
    }
    private AgentMemory newMemory(AgentMemoryService.MemoryOwner owner) {
        AgentMemory memory = new AgentMemory();
        memory.setOwnerKind(owner.ownerKind());
        memory.setUserId(owner.userId());
        memory.setPrincipalId(owner.principalId());
        memory.setSubjectUserId(owner.subjectUserId());
        memory.setImportance(0.5f);
        memory.setConfidence(0.5f);
        memory.setMemoryKind(AgentMemory.MEMORY_KIND_GENERAL);
        memory.setInjectable(true);
        return memory;
    }
    Optional<AgentMemory> findLiveOwnerRow(AgentMemoryService.MemoryOwner owner, String contentSha256) {
        return findLiveByOwner(MemoryWriteRules.requireOwner(owner), contentSha256);
    }
    void attachRefs(AgentMemory memory, List<Ref> requested) {
        Objects.requireNonNull(memory, "memory");
        refs.writeIfAbsent(memory, refs.validate(requested));
    }
    private Optional<AgentMemory> findLiveByOwner(AgentMemoryService.MemoryOwner owner, String hash) {
        List<String> released = List.of(AgentMemory.STATE_INVALIDATED, AgentMemory.STATE_SUPERSEDED);
        return switch (owner.ownerKind()) {
            case AgentMemory.OWNER_KIND_USER -> entityManager.createQuery("""
                            SELECT memory FROM AgentMemory memory
                            WHERE memory.ownerKind = :ownerKind
                              AND memory.userId = :userId
                              AND memory.contentSha256 = :contentSha256
                              AND memory.deletedAt IS NULL
                              AND memory.lifecycleState NOT IN :released
                            """, AgentMemory.class)
                    .setParameter("ownerKind", AgentMemory.OWNER_KIND_USER)
                    .setParameter("userId", owner.userId())
                    .setParameter("contentSha256", hash)
                    .setParameter("released", released)
                    .setMaxResults(1)
                    .getResultStream()
                    .findFirst();
            case AgentMemory.OWNER_KIND_AGENT -> entityManager.createQuery("""
                            SELECT memory FROM AgentMemory memory
                            WHERE memory.ownerKind = :ownerKind
                              AND memory.principalId = :principalId
                              AND memory.contentSha256 = :contentSha256
                              AND memory.deletedAt IS NULL
                              AND memory.lifecycleState NOT IN :released
                            """, AgentMemory.class)
                    .setParameter("ownerKind", AgentMemory.OWNER_KIND_AGENT)
                    .setParameter("principalId", owner.principalId())
                    .setParameter("contentSha256", hash)
                    .setParameter("released", released)
                    .setMaxResults(1)
                    .getResultStream()
                    .findFirst();
            case AgentMemory.OWNER_KIND_AGENT_USER -> entityManager.createQuery("""
                            SELECT memory FROM AgentMemory memory
                            WHERE memory.ownerKind = :ownerKind
                              AND memory.principalId = :principalId
                              AND memory.subjectUserId = :subjectUserId
                              AND memory.contentSha256 = :contentSha256
                              AND memory.deletedAt IS NULL
                              AND memory.lifecycleState NOT IN :released
                            """, AgentMemory.class)
                    .setParameter("ownerKind", AgentMemory.OWNER_KIND_AGENT_USER)
                    .setParameter("principalId", owner.principalId())
                    .setParameter("subjectUserId", owner.subjectUserId())
                    .setParameter("contentSha256", hash)
                    .setParameter("released", released)
                    .setMaxResults(1)
                    .getResultStream()
                    .findFirst();
            default -> throw MemoryWriteRules.invalid("unsupported memory owner kind");
        };
    }
    private void audit(String action, AgentMemory memory, String actorId, UUID authzWorkspaceId,
                       String origin, String sourceRef) {
        ObjectNode detail = objectMapper.createObjectNode();
        detail.put("contentSha256", memory.getContentSha256());
        detail.put("origin", origin);
        detail.put("sourceRef", sourceRef);
        detail.put("refCount", refs.count(memory));
        auditLogger.recordDurableChange(actorId, authzWorkspaceId.toString(), action,
                AgentMemoryService.RESOURCE_TYPE, memory.getId().toString(), detail.toString());
    }
    void auditForget(AgentMemory memory, String actorId, UUID authzWorkspaceId) {
        ObjectNode detail = objectMapper.createObjectNode();
        detail.put("contentSha256", memory.getContentSha256());
        auditLogger.recordDurableChange(actorId, authzWorkspaceId.toString(),
                AgentMemoryService.AUDIT_DELETED, AgentMemoryService.RESOURCE_TYPE,
                memory.getId().toString(), detail.toString());
    }
    void auditUpdate(AgentMemory memory, String actorId, UUID authzWorkspaceId) {
        ObjectNode detail = objectMapper.createObjectNode();
        detail.put("contentSha256", memory.getContentSha256());
        detail.put("pinned", memory.isPinned());
        auditLogger.recordDurableChange(actorId, authzWorkspaceId.toString(),
                AgentMemoryService.AUDIT_UPDATED, AgentMemoryService.RESOURCE_TYPE,
                memory.getId().toString(), detail.toString());
    }
}
