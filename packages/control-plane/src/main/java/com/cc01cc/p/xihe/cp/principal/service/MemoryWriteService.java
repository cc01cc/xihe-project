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

/**
 * task-2006: the only place where a memory row and its structured provenance refs are written.
 *
 * <p>Both the explicit channel ({@code tool|ui|cli}) and the passive producer
 * ({@code passive.summary|passive.judge}) enter here; the public service keeps its historical
 * {@code AgentMemoryService} facade so existing callers and wire semantics do not change. The
 * decision rules move with the write:</p>
 * <ul>
 *   <li>a {@code tool} write without a ref is a candidate; with a ref it may be active, because a
 *       tool assertion without provenance must not become injectable by accident;</li>
 *   <li>passive writes still only produce candidates;</li>
 *   <li>all owner coordinates and all ref columns are derived from server-side inputs, never from
 *       a request body;</li>
 *   <li>the memory row and its refs share one transaction. A ref failure rolls the whole write back,
 *       so there is no memory without its promised provenance.</li>
 * </ul>
 *
 * <p>Dedupe remains {@code (owner shape, content_sha256)} as V267/V269 define it; a hit keeps the
 * original provenance and only refreshes {@code updated_at}. Within one memory, the same ref
 * coordinates are written once (idempotent), which is why a retried explicit write cannot grow
 * duplicate refs.</p>
 */
@Service
public class MemoryWriteService {

    /** A bounded reference supplied by the server-side write channel. */
    public record Ref(String refKind, String refId, UUID workspaceId, UUID sessionId, UUID runId,
                      String locator, String excerptHash) {

        /** A locator-less reference: the common shape when only the resource identity is known. */
        public static Ref of(String refKind, String refId, UUID workspaceId, UUID sessionId,
                             UUID runId) {
            return new Ref(refKind, refId, workspaceId, sessionId, runId, null, null);
        }
    }

    /** Explicit channel write: owner coordinates are chosen by the caller, content by the channel. */
    public record ExplicitWrite(AgentMemoryService.MemoryOwner owner, UUID authzWorkspaceId,
                                String content, String origin, String sourceRef, boolean pinned,
                                String actorId, List<Ref> refs, String slotKey, boolean conflict) {

        /** Pre-task-1917 constructor: no slot, content-only dedupe. */
        public ExplicitWrite(AgentMemoryService.MemoryOwner owner, UUID authzWorkspaceId,
                             String content, String origin, String sourceRef, boolean pinned,
                             String actorId, List<Ref> refs) {
            this(owner, authzWorkspaceId, content, origin, sourceRef, pinned, actorId, refs,
                    null, false);
        }
    }

    /** Passive producer write: always a candidate and never pinned. */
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

    /** The explicit path. {@code tool} without refs is candidate; otherwise an active write. */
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
            // A dedupe hit keeps the assertion and its original provenance; the same ref coordinates
            // are still recorded so a provenance backfill is not lost.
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
        // D-2009: a tool assertion without a ref has no verified source and must stay a candidate.
        // An explicit channel with refs may be active; passive never reaches this branch.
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

    /**
     * The slot-aware explicit write.
     *
     * <p>Two rules meet here and must not be confused:</p>
     * <ul>
     *   <li>content dedupe is owner-wide ({@code content_sha256}, V269) and decides whether the
     *       assertion already exists;</li>
     *   <li>a slot is one semantic position inside the same owner tuple. An UPDATE supersedes every
     *       live row in that slot; a CONFLICT keeps them active and joins one group.</li>
     * </ul>
     * <p>A row that leaves the conflict group rejoins the one-live-row index immediately, which is
     * why an UPDATE clears the surviving row's group and the V281 index excludes conflict members.</p>
     */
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
            // Conflict rows must leave the V281 slot index (which excludes conflict members) before
            // this row joins the group. In the UPDATE branch the survivors are superseded, so no such
            // ordering exists. For a one-member conflict the row itself must carry a group id too.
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

    /**
     * Puts every live slot member into one conflict group. The rows are flushed before the new
     * member arrives: the V281 slot index ignores conflict members, and the order makes that
     * predicate visible to the database before the second live row is inserted.
     */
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

    /** UPDATE: every other live slot member becomes superseded; the survivor points at the newest. */
    private UUID supersedeOthers(List<AgentMemory> others, AgentMemory survivor) {
        if (others.isEmpty()) {
            return null;
        }
        supersedeSlot(others);
        memories.saveAllAndFlush(others);
        survivor.setSupersedesMemoryId(others.get(0).getId());
        return null;
    }

    /** Superseded members are not pinned: V267 keeps {@code pinned ⇒ active} mechanical. */
    private static void supersedeSlot(List<AgentMemory> rows) {
        for (AgentMemory row : rows) {
            row.setLifecycleState(AgentMemory.STATE_SUPERSEDED);
            if (row.isPinned()) {
                row.setPinned(false);
                row.setPinnedBy(null);
            }
        }
    }

    /** The passive path: always a candidate, never pinned, still with structured refs. */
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

    /** The only candidate → active transition: an explicit channel wrote the same assertion. */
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

    /**
     * A write without refs for an explicit channel that is not {@code tool} remains active (the
     * UI/CLI already carry its own source_ref). A tool write needs at least one ref to leave
     * candidate. A passive write never calls this method.
     */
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

    /**
     * The update path's collision probe: same live-row predicate as the write path, so an
     * invalidated/superseded assertion no longer blocks an edit that would otherwise be legal under
     * the V269 dedupe key. Package-private: this is an internal service seam, not a new write API.
     */
    Optional<AgentMemory> findLiveOwnerRow(AgentMemoryService.MemoryOwner owner, String contentSha256) {
        return findLiveByOwner(MemoryWriteRules.requireOwner(owner), contentSha256);
    }

    /**
     * task-1927: attach structured provenance to a candidate that had to be written without refs.
     *
     * <p>D-2009 makes {@code tool + no ref} the only schema-legal tool candidate shape; a tool write
     * that carries refs is active. Extraction must therefore land the candidate first and attach its
     * refs in the same transaction, through the one ref writer (so ref validation, dedupe and the
     * "no ref without provenance" rule stay single-sourced). Package-private: this is an internal
     * seam for the extraction service, not a new write API.</p>
     */
    void attachRefs(AgentMemory memory, List<Ref> requested) {
        Objects.requireNonNull(memory, "memory");
        refs.writeIfAbsent(memory, refs.validate(requested));
    }

    private Optional<AgentMemory> findLiveByOwner(AgentMemoryService.MemoryOwner owner, String hash) {
        // D-2009 §3: invalidated/superseded rows release the content key. Keeping them in the probe
        // would resurrect the failed assertion on the next identical write, contradicting the
        // V269 dedupe predicate and the "the old failed row is not reused" contract.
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

    /**
     * UPDATE on one slot: every live member becomes superseded, the newest one is the pointer target,
     * and pinned members are unpinned in the same update because V267 requires pinned ⇒ active.
     */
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

    /** The archive audit lives here so the memory and the write service share one detail shape. */
    void auditForget(AgentMemory memory, String actorId, UUID authzWorkspaceId) {
        ObjectNode detail = objectMapper.createObjectNode();
        detail.put("contentSha256", memory.getContentSha256());
        auditLogger.recordDurableChange(actorId, authzWorkspaceId.toString(),
                AgentMemoryService.AUDIT_DELETED, AgentMemoryService.RESOURCE_TYPE,
                memory.getId().toString(), detail.toString());
    }

    /** An in-place edit audit: hash and pin only, never the raw assertion text. */
    void auditUpdate(AgentMemory memory, String actorId, UUID authzWorkspaceId) {
        ObjectNode detail = objectMapper.createObjectNode();
        detail.put("contentSha256", memory.getContentSha256());
        detail.put("pinned", memory.isPinned());
        auditLogger.recordDurableChange(actorId, authzWorkspaceId.toString(),
                AgentMemoryService.AUDIT_UPDATED, AgentMemoryService.RESOURCE_TYPE,
                memory.getId().toString(), detail.toString());
    }

}
