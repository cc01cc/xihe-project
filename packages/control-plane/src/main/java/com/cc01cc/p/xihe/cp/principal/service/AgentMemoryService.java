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

/**
 * PLAN-0629 M1 (V99) + task-2006: the memory write/read facade — dedupe, soft delete and provenance.
 *
 * <p>Scope of this class: the durable rules only. There is <b>no</b> API and no UI yet (M1-3). Two
 * families of writers exist and they never share an entry point:</p>
 * <ul>
 *   <li>{@link #remember(MemoryWrite)} — the three <b>explicit</b> channels ({@code tool|ui|cli}).
 *       The actual write and the structured refs are owned by {@link MemoryWriteService}; a tool
 *       assertion without a ref lands as a candidate under D-2009.</li>
 *   <li>{@link #rememberPassive(PassiveWrite)} — the M1-6 <b>system-side</b> channels
 *       ({@code passive.summary|passive.judge}), which can only ever produce
 *       {@code status=candidate} (D29-26/27). A candidate is invisible to injection and listing until
 *       an explicit channel writes the same assertion, which is the only promotion path.</li>
 * </ul>
 * <p>There is deliberately still no "silently effective" auto write: D29-24 rejected writes that take
 * effect on their own, and the DB pairs {@code origin LIKE 'passive.%'} with {@code status='candidate'}
 * so neither service nor future caller can bypass the pairing.</p>
 *
 * <p>Three mechanical guarantees, in order of authority:</p>
 * <ol>
 *   <li><b>Database</b> (V267/V269): the owner tuple, {@code passive origin ⇒ non-active},
 *       {@code pinned_by ∈ ui|cli}, {@code pinned ⇒ active}, the dedupe partial index and the content
 *       bound;</li>
 *   <li><b>This service</b>: the explicit path refuses passive origins and the passive path refuses
 *       explicit ones, the tool channel can never pin, {@code content_sha256} is computed from the
 *       normalised text and never taken from a caller;</li>
 *   <li><b>API layer (M1-3)</b>: {@code MEMORY_WRITE} authorization + approval gate, and the
 *       {@code source_ref} injection (run id / user id / command digest).</li>
 * </ol>
 *
 * <p>Not done here on purpose: the principal/workspace existence checks and the authorization of the
 * actor. They belong to the API layer, which is the only place that knows "who is asking, and in which
 * run"; the FK constraints still make a dangling write fail loudly instead of silently succeeding.</p>
 *
 * <p>User ruling 2026-11-04 (V107): memory is <b>subject-scoped</b>. A {@code workspaceId} still travels
 * with every call, but only as the <b>authorization and audit context</b> ("which workspace's grant
 * allowed this call, and where the audit row is filed") — it is no longer part of any storage key.
 * Hence the parameter name {@code authzWorkspaceId}: reading it as "the memory's workspace" is exactly
 * the bug this ruling removed.</p>
 */
@Service
public class AgentMemoryService {

    /** Audited actions (durable, resource type {@code agent_memory}). */
    public static final String AUDIT_CREATED = "memory_created";
    public static final String AUDIT_DEDUPE_HIT = "memory_dedupe_hit";
    /** M1-6: the only candidate → active transition, and it is driven by an explicit channel. */
    public static final String AUDIT_PROMOTED = "memory_promoted";
    public static final String AUDIT_DELETED = "memory_deleted";
    /** PLAN-0629 M1-5: in-place edit of an already visible assertion (content and/or pin). */
    public static final String AUDIT_UPDATED = "memory_updated";
    /** task-2007: a source resource disappeared, so every memory that referenced it was invalidated. */
    public static final String AUDIT_INVALIDATED = "memory_invalidated";
    public static final String RESOURCE_TYPE = "agent_memory";

    /** Only these channels may set {@code pinned} (an agent tool must never pin its own memory). */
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

    /**
     * task-2006: the three owner shapes of V267. The service derives the tuple from a verified
     * principal / acting-user context at the API boundary; the record itself is only a carrier and is
     * validated again by the write service.
     */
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

    /**
     * One write from one channel.
     *
     * @param origin the channel that produced the write ({@code tool|ui|cli}); the service derives
     *     {@code status} from it and refuses the passive values in v1
     * @param sourceRef the channel's own provenance ({@code tool=runId}, {@code ui=userId},
     *     {@code cli=command digest}). The API layer must inject it — never take it from a request body,
     *     and never let a model supply it through tool arguments
     * @param pinned only honoured for the {@code ui}/{@code cli} channels
     * @param actorId the audit actor (the agent principal for {@code tool}, the user otherwise)
     * @param authzWorkspaceId the workspace whose grant authorized this write; audit and authorization
     *     context only — the row itself is subject-scoped (V107)
     */
    public record MemoryWrite(MemoryOwner owner, UUID authzWorkspaceId, String content,
                              String origin, String sourceRef, boolean pinned, String actorId,
                              List<MemoryWriteService.Ref> refs, String slotKey,
                              boolean conflict) {

        /** Pre-task-1917 writes keep no slot: the content-only dedupe stays exactly as before. */
        public MemoryWrite(MemoryOwner owner, UUID authzWorkspaceId, String content, String origin,
                           String sourceRef, boolean pinned, String actorId,
                           List<MemoryWriteService.Ref> refs) {
            this(owner, authzWorkspaceId, content, origin, sourceRef, pinned, actorId, refs,
                    null, false);
        }

        /** Compatibility constructor for the frozen agent-only wire. */
        public MemoryWrite(UUID principalId, UUID authzWorkspaceId, String content, String origin,
                           String sourceRef, boolean pinned, String actorId) {
            this(MemoryOwner.agent(principalId), authzWorkspaceId, content, origin, sourceRef,
                    pinned, actorId, List.of(), null, false);
        }
    }

    /**
     * One write from a <b>system-side</b> (passive) producer, PLAN-0629 M1-6 / D29-26.
     *
     * @param origin {@code passive.summary} or {@code passive.judge} only; the explicit channels have
     *     their own entry point ({@link #remember(MemoryWrite)}) so a caller cannot pick a channel
     * @param sourceRef the natural idempotency key of the producer
     *     ({@code passive.<mode>:<sessionId>:<compaction cursor>})
     * @param actorId the durable audit actor — a <b>user</b> id (the session owner whose session produced
     *     the write), because {@code audit_logs.user_id} is a user foreign key. The subject is not the
     *     actor of a system-side write, and its id would not satisfy the FK.
     * @param authzWorkspaceId the workspace whose context produced the write; audit context only (V107)
     */
    public record PassiveWrite(MemoryOwner owner, UUID authzWorkspaceId, String content,
                               String origin, String sourceRef, String actorId,
                               List<MemoryWriteService.Ref> refs) {

        /**
         * Compatibility constructor for the frozen passive producers. The legacy record exposed
         * {@code principalId()}; this accessor keeps that caller contract while storage keys on the
         * owner tuple.
         */
        public PassiveWrite(UUID principalId, UUID authzWorkspaceId, String content, String origin,
                            String sourceRef, String actorId) {
            this(MemoryOwner.agent(principalId), authzWorkspaceId, content, origin, sourceRef,
                    actorId, List.of());
        }

        public UUID principalId() {
            return owner() == null ? null : owner().principalId();
        }
    }

    /**
     * Stores (or dedupe-hits) one assertion.
     *
     * <p>Dedupe semantics (Lead ruling 2026-11-02): a hit only refreshes {@code updated_at}. The stored
     * {@code source_ref} and {@code created_at} keep the <b>original</b> provenance — the same content
     * hash means the assertion did not change, and rewriting its origin would lose the real source. The
     * hit itself is still recorded durably ({@code memory_dedupe_hit} with the hitting channel).</p>
     *
     * <p>PLAN-0629 M1-6 adds the one exception, and it is not a passive path: when the hit row is a
     * <b>candidate</b>, an explicit channel writing the same assertion <b>promotes</b> it (status →
     * active, origin/source_ref → the explicit channel, audited as {@code memory_promoted}). Leaving it
     * a candidate would make an explicit write silently ineffective — the caller would get success while
     * the assertion never becomes visible. The candidate → active transition therefore exists, and this
     * is the only place it happens.</p>
     */
    @Transactional
    public AgentMemory remember(MemoryWrite write) {
        if (write == null) {
            throw invalid("memory write is required");
        }
        return writes.remember(new MemoryWriteService.ExplicitWrite(write.owner(),
                write.authzWorkspaceId(), write.content(), write.origin(), write.sourceRef(),
                write.pinned(), write.actorId(), write.refs(), write.slotKey(), write.conflict()));
    }

    /**
     * Stores one <b>passive</b> assertion, PLAN-0629 M1-6 / D29-26/27: always a
     * {@code status=candidate}, never pinned, never injected.
     *
     * <p>Three outcomes, and only the first two are normal:</p>
     * <ul>
     *   <li>no live row with this content ⇒ a candidate is written ({@code memory_created});</li>
     *   <li>a candidate with this content exists ⇒ dedupe hit ({@code updated_at} refreshed only);</li>
     *   <li>an <b>active</b> row with this content exists ⇒ {@link Optional#empty()}: the assertion is
     *       already in effect, and a passive path must not touch an active row (not even its
     *       {@code updated_at}, which would reorder injection behind the user's back). The caller logs
     *       this as {@code skipped}/{@code already_active}.</li>
     * </ul>
     *
     * <p>Idempotency of "one write per session end" is <b>not</b> this method's job — the natural key is
     * {@code source_ref}, which the producer owns (see {@link #passiveAlreadyWritten}). The dedupe probe
     * here is the D29-32 content rule and stays as the second line of defence.</p>
     */
    @Transactional
    public Optional<AgentMemory> rememberPassive(PassiveWrite write) {
        if (write == null) {
            throw invalid("memory passive write is required");
        }
        return writes.rememberPassive(new MemoryWriteService.PassiveWrite(write.owner(),
                write.authzWorkspaceId(), write.content(), write.origin(), write.sourceRef(),
                write.actorId(), write.refs()));
    }

    /**
     * Has this passive write already landed? The natural key is {@code source_ref}
     * ({@code passive.<mode>:<sessionId>:<compaction cursor>}), so one session end writes at most once
     * even if the summary text differs between attempts.
     *
     * <p>Subject-level since V107: the same producer cursor cannot land twice regardless of which
     * workspace the session belonged to, so no workspace is needed here.</p>
     */
    @Transactional(readOnly = true)
    public boolean passiveAlreadyWritten(UUID principalId, String sourceRef) {
        if (principalId == null) {
            throw invalid("memory subject (principalId) is required");
        }
        return memories.existsByOwnerKindAndPrincipalIdAndSourceRefAndDeletedAtIsNull(
                AgentMemory.OWNER_KIND_AGENT, principalId, requireSourceRef(sourceRef));
    }

    /**
     * Soft-deletes one assertion ("forget"). The row stays for the audit trail, the dedupe key stops
     * matching ({@code WHERE deleted_at IS NULL}), so the same content may be written again later.
     *
     * @param authzWorkspaceId the workspace whose grant authorized the call; audit context only (V107)
     * @throws CpApiException 404 {@code MEMORY_NOT_FOUND} when the id does not belong to this subject
     *     — a foreign id must be indistinguishable from a missing one
     */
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

    /**
     * One in-place edit from the API layer, PLAN-0629 M1-5: change the content and/or the pin of an
     * already <b>visible</b> assertion.
     *
     * <p>Parameters are nullable on purpose — {@code PATCH} semantics: {@code null} means "leave it
     * alone", so pinning without retyping the content cannot accidentally rewrite the hash.</p>
     *
     * <p>Why this is not {@link #remember(MemoryWrite)} again: a re-write of changed content would
     * create a second row and leave the old assertion in effect (injection would carry both). The row
     * keeps its identity (id, {@code created_at}, {@code origin}/{@code source_ref} provenance) and
     * only the assertion text changes — the audit trail of every edit is a separate
     * {@code memory_updated} record keyed by the same id.</p>
     *
     * <p>Editable means <b>live and active</b>. A {@code candidate} is invisible to listing and
     * injection (D29-26/27), so addressing one by id answers the same 404 as a missing id — this
     * service offers no invisible write path, and promotion stays the explicit-channel rule from
     * {@link #remember(MemoryWrite)}.</p>
     *
     * @throws CpApiException 400 when nothing would change or the content is invalid after
     *     normalisation; 404 {@code MEMORY_NOT_FOUND} for a foreign/deleted/candidate id; 409
     *     {@code MEMORY_DUPLICATE} when an edit would collide with another live assertion of the same
     *     subject (the dedupe index would otherwise reject the save as a bare 500)
     */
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
                // Same rule as remember(): the dedupe key is (principal, content_sha256) since V107
                // (and V106 before it dropped the type column) — one sentence is one assertion.
                // D-2009 §3 / V269: an invalidated/superseded row released the dedupe key, so it must
                // not be read as a collision here either. Reuse the write service's live-row probe so
                // the create path and the edit path cannot disagree on which states occupy the key.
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
            // V99: pinned/pinned_by are true/false together and pinned_by may only be ui|cli.
            memory.setPinnedBy(update.pinned() ? AgentMemory.ORIGIN_UI : null);
        }
        AgentMemory saved = memories.saveAndFlush(memory);
        auditUpdate(saved, update.authzWorkspaceId(), update.actorId());
        return saved;
    }

    /** One edit from one channel; both fields nullable so a pin flip cannot rewrite the content. */
    public record MemoryUpdate(UUID principalId, UUID authzWorkspaceId, UUID memoryId, String content,
                               Boolean pinned, String actorId) {}

    /**
     * task-2007: one source resource that no longer exists. Exactly one coordinate mode is valid:
     * a structured {@code (ref_kind, ref_id)} pair, a session column, or a run column. The session and
     * run modes are column lookups because their values are server-side foreign keys; a caller must not
     * have to stringify a UUID into {@code ref_id} to find them.
     */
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

    /**
     * Invalidates every live memory that referenced a source resource that has been deleted or is no
     * longer valid.
     *
     * <p>{@code invalidated}, not {@code stale}, is the terminal state here: V269 / D-2009 keeps
     * {@code stale} inside the dedupe key, while {@code invalidated} releases it. A source that is gone
     * cannot revive, so keeping its content key occupied would block the legitimate re-write of the same
     * assertion from another surviving source. The memory row and all of its ref rows stay in place; the
     * audit row records the old state and pin without copying raw memory content.</p>
     *
     * <p>A pinned row must be unpinned in the same update. V267 requires {@code pinned ⇒ active}, and
     * there is no "pinned invalidated" state to preserve; the audit carries {@code pinnedBefore} so the
     * history is still observable.</p>
     *
     * <p>Rows already in a terminal state ({@code invalidated}/{@code superseded}) and soft-deleted
     * rows are left untouched. Calling the entry twice is therefore a no-op, not a second audit trail
     * for the same disappearance.</p>
     *
     * @return the number of memory rows that changed from a live state to {@code invalidated}
     */
    @Transactional
    public int invalidateReferencedMemories(RefInvalidation invalidation, UUID authzWorkspaceId,
                                            String actorId) {
        return invalidateReferencedMemories(invalidation, null, authzWorkspaceId, actorId);
    }

    /**
     * The explicit-owner overload of {@link #invalidateReferencedMemories(RefInvalidation, UUID,
     * String)}.
     *
     * <p>When the caller has already authenticated the source owner (for example a file or run delete
     * that belongs to one user), passing that owner here prevents a same-named ref from another
     * principal from being invalidated by coincidence. The three V267 owner shapes are the only
     * accepted values; {@code null} keeps the historical "match every owner" behavior for maintenance
     * sweeps that are explicitly global.</p>
     */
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
                // The source owner is a real boundary: a same-named ref of another principal must not
                // become collateral of this call, even when a maintenance sweep has no per-row auth.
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

    /** Live + active, or the same 404 a missing id gets. */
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

    /**
     * D29-34 injection read: active, live, injectable rows of one <b>subject</b>, pinned first.
     *
     * <p>Delegates to {@link MemoryReadService} so there is one lifecycle predicate. No workspace
     * parameter on purpose (V107): an agent's memory is one set across every workspace it is bound to,
     * so an injection read that took a workspace could silently reintroduce the partitioning this
     * ruling removed.</p>
     */
    @Transactional(readOnly = true)
    public List<AgentMemory> activeMemories(UUID principalId) {
        return reads.injectableAgentMemories(principalId);
    }

    /**
     * The API read face (PLAN-0629 M1-4/M1-5), with the Lead's 2026-11-03 archive ruling baked in.
     *
     * <p>{@code includeArchived=false} is exactly {@link #activeMemories}: what is in effect right now.
     * {@code true} additionally returns the soft-deleted rows so the UI can show an "归档" view — the
     * row is not gone (audit keeps it) and the dedupe key is free, so "归档" and "删除" are different
     * promises and the wire must let the UI tell them apart ({@code archived}/{@code deletedAt}).</p>
     *
     * <p>Candidates are never listed in either mode: D29-26/27 makes them invisible until an explicit
     * channel promotes them, and a hidden-but-listed row would be a second, accidental write path.</p>
     *
     * <p>Subject-level since V107: the caller passes the workspace only for authorization, and it is
     * not consulted here — the listing is the same memory set in every workspace.</p>
     */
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
        // RETIRED: the archived (soft-deleted) rows only. Filtered here rather than in a third finder —
        // the result set is already bounded by the subject, and one predicate keeps the
        // "archived == deleted_at IS NOT NULL" rule in exactly one place.
        return rows.stream().filter(row -> row.getDeletedAt() != null).toList();
    }

    /**
     * task-2001: one addressable row for the Agent-owned user partition.
     *
     * <p>The path carries the Agent principal, not a target user. Only a live, active
     * {@code agent_user} row authored for that principal is addressable here; the subject user is
     * read from the stored row. User-global and Agent-private memory remain on their existing
     * listing/export faces, so this route cannot turn a client-supplied id into a second owner
     * tuple.</p>
     */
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

    /**
     * The read face's status filter (Lead ruling 2026-11-03: "删除" is an archive, and a soft delete
     * without a way to read it back looks like data loss).
     *
     * <p>Deliberately not a new stored status: {@code retired} is the existing V99
     * {@code deleted_at IS NOT NULL}, and {@code all} means both. Candidates are excluded by every
     * mode — they are invisible until an explicit channel promotes them (D29-26/27).</p>
     */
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
