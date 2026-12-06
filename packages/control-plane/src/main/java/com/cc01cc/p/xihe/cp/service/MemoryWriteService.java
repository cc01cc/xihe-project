package com.cc01cc.p.xihe.cp.service;

import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.entity.AgentMemory;
import com.cc01cc.p.xihe.cp.entity.MemoryRef;
import com.cc01cc.p.xihe.cp.repository.AgentMemoryRepository;
import com.cc01cc.p.xihe.cp.repository.MemoryRefRepository;
import jakarta.persistence.EntityManager;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.ArrayList;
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
                                String actorId, List<Ref> refs) {}

    /** Passive producer write: always a candidate and never pinned. */
    public record PassiveWrite(AgentMemoryService.MemoryOwner owner, UUID authzWorkspaceId,
                               String content, String origin, String sourceRef, String actorId,
                               List<Ref> refs) {}

    private final AgentMemoryRepository memories;
    private final MemoryRefRepository refs;
    private final EntityManager entityManager;
    private final AuditLogger auditLogger;
    private final ObjectMapper objectMapper;

    public MemoryWriteService(AgentMemoryRepository memories, MemoryRefRepository refs,
                              EntityManager entityManager, AuditLogger auditLogger,
                              ObjectMapper objectMapper) {
        this.memories = memories;
        this.refs = refs;
        this.entityManager = entityManager;
        this.auditLogger = auditLogger;
        this.objectMapper = objectMapper;
    }

    /** The explicit path. {@code tool} without refs is candidate; otherwise an active write. */
    @Transactional
    public AgentMemory remember(ExplicitWrite write) {
        Objects.requireNonNull(write, "write");
        AgentMemoryService.MemoryOwner owner = requireOwner(write.owner());
        requireAuthzContext(owner, write.authzWorkspaceId());
        String origin = requireExplicitOrigin(write.origin());
        String sourceRef = requireSourceRef(write.sourceRef());
        boolean pinned = write.pinned();
        if (pinned && !AgentMemoryService.PIN_CHANNELS.contains(origin)) {
            throw invalid("pinned memory can only be set by the ui or cli channel; "
                    + "the agent tool must not pin its own memory");
        }
        List<Ref> validatedRefs = validateRefs(write.refs());
        String normalized = normalizeContent(write.content());
        String hash = AgentMemoryNormalizer.sha256Hex(normalized);

        Optional<AgentMemory> existing = findLiveByOwner(owner, hash);
        if (existing.isPresent()) {
            AgentMemory row = existing.get();
            if (AgentMemory.STATE_CANDIDATE.equals(row.getLifecycleState())) {
                return promote(row, owner, origin, sourceRef, normalized, pinned,
                        write.actorId(), write.authzWorkspaceId(), validatedRefs);
            }
            // A dedupe hit keeps the assertion and its original provenance; the same ref coordinates
            // are still recorded so a provenance backfill is not lost.
            writeRefsIfAbsent(row, validatedRefs);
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
        writeRefsIfAbsent(saved, validatedRefs);
        audit(AgentMemoryService.AUDIT_CREATED, saved, write.actorId(),
                write.authzWorkspaceId(), origin, sourceRef);
        return saved;
    }

    /** The passive path: always a candidate, never pinned, still with structured refs. */
    @Transactional
    public Optional<AgentMemory> rememberPassive(PassiveWrite write) {
        Objects.requireNonNull(write, "write");
        AgentMemoryService.MemoryOwner owner = requireOwner(write.owner());
        requireAuthzContext(owner, write.authzWorkspaceId());
        String origin = requirePassiveOrigin(write.origin());
        String sourceRef = requireSourceRef(write.sourceRef());
        List<Ref> validatedRefs = validateRefs(write.refs());
        String normalized = normalizeContent(write.content());
        String hash = AgentMemoryNormalizer.sha256Hex(normalized);

        Optional<AgentMemory> existing = findLiveByOwner(owner, hash);
        if (existing.isPresent()) {
            AgentMemory row = existing.get();
            if (AgentMemory.STATE_ACTIVE.equals(row.getLifecycleState())) {
                return Optional.empty();
            }
            writeRefsIfAbsent(row, validatedRefs);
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
        writeRefsIfAbsent(saved, validatedRefs);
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
        writeRefsIfAbsent(saved, validatedRefs);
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
        return findLiveByOwner(requireOwner(owner), contentSha256);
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
            default -> throw invalid("unsupported memory owner kind");
        };
    }

    /**
     * Writes the refs that this memory does not have yet. The same coordinates are a no-op, so a
     * repeated explicit write or a durable dedupe hit stays idempotent.
     */
    private void writeRefsIfAbsent(AgentMemory memory, List<Ref> requested) {
        if (requested.isEmpty()) {
            return;
        }
        List<MemoryRef> existing = new ArrayList<>(refs.findByMemoryIdOrderByCreatedAtAsc(memory.getId()));
        for (Ref ref : requested) {
            if (existing.stream().anyMatch(row -> sameRef(row, ref))) {
                continue;
            }
            MemoryRef row = new MemoryRef();
            row.setMemoryId(memory.getId());
            row.setRefKind(ref.refKind());
            row.setRefId(ref.refId());
            row.setWorkspaceId(ref.workspaceId());
            row.setSessionId(ref.sessionId());
            row.setRunId(ref.runId());
            row.setLocator(ref.locator());
            row.setExcerptHash(ref.excerptHash());
            existing.add(refs.saveAndFlush(row));
        }
    }

    private static boolean sameRef(MemoryRef row, Ref ref) {
        return Objects.equals(row.getRefKind(), ref.refKind())
                && Objects.equals(row.getRefId(), ref.refId())
                && Objects.equals(row.getWorkspaceId(), ref.workspaceId())
                && Objects.equals(row.getSessionId(), ref.sessionId())
                && Objects.equals(row.getRunId(), ref.runId())
                && Objects.equals(row.getLocator(), ref.locator())
                && Objects.equals(row.getExcerptHash(), ref.excerptHash());
    }

    /**
     * Ref validation: the vocabulary and lengths are server-side, so a caller cannot smuggle an
     * unbounded locator or an arbitrary {@code ref_kind}. {@code excerpt_hash} is either absent or a
     * lowercase SHA-256 hex string.
     */
    static List<Ref> validateRefs(List<Ref> requested) {
        if (requested == null) {
            return List.of();
        }
        List<Ref> validated = new ArrayList<>(requested.size());
        for (Ref ref : requested) {
            if (ref == null) {
                throw invalid("memory ref must not be null");
            }
            String kind = ref.refKind();
            if (kind == null || !MemoryRef.REF_KINDS.contains(kind)) {
                throw invalid("memory ref kind must be one of " + MemoryRef.REF_KINDS);
            }
            String refId = requireBounded("memory ref id", ref.refId(), MemoryRef.MAX_REF_ID_LENGTH);
            String locator = optionalBounded("memory ref locator", ref.locator(),
                    MemoryRef.MAX_LOCATOR_LENGTH);
            String excerptHash = requireExcerptHash(ref.excerptHash());
            if (excerptHash != null && locator == null) {
                throw invalid("memory ref with an excerpt hash must carry its locator");
            }
            validated.add(new Ref(kind, refId, ref.workspaceId(), ref.sessionId(), ref.runId(),
                    locator, excerptHash));
        }
        return List.copyOf(validated);
    }

    private static String requireExcerptHash(String value) {
        if (value == null) {
            return null;
        }
        if (value.length() != MemoryRef.EXCERPT_HASH_LENGTH
                || !value.matches("^[0-9a-f]{64}$")) {
            throw invalid("memory ref excerpt hash must be 64 lowercase hex characters");
        }
        return value;
    }

    static String normalizeContent(String content) {
        String normalized = AgentMemoryNormalizer.normalize(content);
        if (normalized.isEmpty()) {
            throw invalid("memory content must contain at least one visible character");
        }
        if (normalized.length() > AgentMemory.MAX_CONTENT_LENGTH) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "MEMORY_CONTENT_TOO_LONG",
                    "memory content must be at most " + AgentMemory.MAX_CONTENT_LENGTH
                            + " characters after normalisation");
        }
        return normalized;
    }

    private static AgentMemoryService.MemoryOwner requireOwner(AgentMemoryService.MemoryOwner owner) {
        if (owner == null) {
            throw invalid("memory owner is required");
        }
        String kind = owner.ownerKind();
        if (!AgentMemory.OWNER_KIND_USER.equals(kind)
                && !AgentMemory.OWNER_KIND_AGENT.equals(kind)
                && !AgentMemory.OWNER_KIND_AGENT_USER.equals(kind)) {
            throw invalid("memory owner kind must be user, agent, or agent_user");
        }
        boolean userShape = AgentMemory.OWNER_KIND_USER.equals(kind)
                ? owner.userId() != null && owner.principalId() == null && owner.subjectUserId() == null
                : owner.userId() == null;
        boolean principalShape = AgentMemory.OWNER_KIND_AGENT.equals(kind)
                ? owner.principalId() != null && owner.subjectUserId() == null
                : true;
        boolean agentUserShape = AgentMemory.OWNER_KIND_AGENT_USER.equals(kind)
                ? owner.principalId() != null && owner.subjectUserId() != null
                : true;
        if (!userShape || !principalShape || !agentUserShape) {
            throw invalid("memory owner coordinates do not match the " + kind + " shape");
        }
        return owner;
    }

    private static void requireAuthzContext(AgentMemoryService.MemoryOwner owner, UUID authzWorkspaceId) {
        if (owner == null || authzWorkspaceId == null) {
            throw invalid("memory writes require an owner and an authorization workspace");
        }
    }

    private static String requireExplicitOrigin(String origin) {
        if (origin == null || !AgentMemory.V1_WRITE_ORIGINS.contains(origin)) {
            throw invalid("memory origin must be one of " + AgentMemory.V1_WRITE_ORIGINS
                    + "; passive memory writes are not available in v1");
        }
        return origin;
    }

    private static String requirePassiveOrigin(String origin) {
        if (origin == null || !AgentMemory.PASSIVE_WRITE_ORIGINS.contains(origin)) {
            throw invalid("passive memory origin must be one of " + AgentMemory.PASSIVE_WRITE_ORIGINS);
        }
        return origin;
    }

    private static String requireSourceRef(String sourceRef) {
        return requireBounded("memory sourceRef", sourceRef, AgentMemory.MAX_SOURCE_REF_LENGTH);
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

    private void audit(String action, AgentMemory memory, String actorId, UUID authzWorkspaceId,
                       String origin, String sourceRef) {
        ObjectNode detail = objectMapper.createObjectNode();
        detail.put("contentSha256", memory.getContentSha256());
        detail.put("origin", origin);
        detail.put("sourceRef", sourceRef);
        detail.put("refCount", refs.countByMemoryId(memory.getId()));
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

    private static CpApiException invalid(String detail) {
        return new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", detail);
    }
}
