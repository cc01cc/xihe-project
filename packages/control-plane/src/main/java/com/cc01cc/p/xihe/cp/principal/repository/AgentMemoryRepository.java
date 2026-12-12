package com.cc01cc.p.xihe.cp.principal.repository;

import com.cc01cc.p.xihe.cp.principal.entity.AgentMemory;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Memory rows are read through the owner tuple — the agent shapes key on
 * {@code principal_id}, the user shape on {@code user_id}. The workspace is not a key: the same agent
 * principal sees one memory set everywhere it is bound, and authorization is decided by the caller.
 *
 * <p>Every finder carries the owner predicate, so a query cannot accidentally cross the ownership
 * boundary. The current CP chain writes only {@code owner_kind=agent}; the other owner shapes are
 * storage vocabulary without a writer yet.</p>
 */
@Repository
public interface AgentMemoryRepository extends JpaRepository<AgentMemory, UUID> {

    /**
     * Dedupe probe: live rows only (a soft-deleted row must not block a re-write).
     *
     * <p>Key is {@code (principal, content_sha256)}: the same sentence is the same assertion
     * regardless of channel or of the workspace the write came from.</p>
     *
     * <p>The uniqueness key excludes {@code STATE_INVALIDATED}/{@code STATE_SUPERSEDED} rows
     * ({@code STATE_STALE} stays in, as a transient decay state). This finder still matches every live
     * row, so the caller applies the terminal-state predicate; folding it in here would change write
     * semantics that belong to the lifecycle read side.</p>
     */
    Optional<AgentMemory> findByOwnerKindAndPrincipalIdAndContentSha256AndDeletedAtIsNull(
            String ownerKind, UUID principalId, String contentSha256);

    /**
     * Idempotency probe for a passive write: has this exact one already landed? The natural key is
     * {@code source_ref} ({@code passive.<mode>:<sessionId>:<compaction cursor>}), which is why the same
     * session end cannot write twice even when the summary text differs between attempts. Live rows
     * only — a rejected (soft-deleted) candidate must not block a later write.
     */
    boolean existsByOwnerKindAndPrincipalIdAndSourceRefAndDeletedAtIsNull(
            String ownerKind, UUID principalId, String sourceRef);

    /** Injection read: pinned first, then freshest; only the requested status. */
    List<AgentMemory> findByOwnerKindAndPrincipalIdAndLifecycleStateAndDeletedAtIsNullOrderByPinnedDescUpdatedAtDesc(
            String ownerKind, UUID principalId, String lifecycleState);

    /**
     * Decay sweep: the live rows that may still expire. Pinned rows are filtered in the
     * service so "pinned never decays" is visible next to the expiry rule rather than hidden in a
     * repository name.
     */
    List<AgentMemory> findByLifecycleStateInAndDeletedAtIsNull(List<String> lifecycleStates);

    /**
     * The one predicate the injection read face uses. Active is the only injectable
     * lifecycle state; {@code STATE_STALE}/{@code STATE_SUPERSEDED}/{@code STATE_INVALIDATED} are
     * deliberately absent, and {@code STATE_CANDIDATE} is excluded with them.
     * {@code injectable} is kept here as well so a later sensitive-class gate
     * cannot be bypassed by a direct repository call.
     *
     * <p>The declared validity window is part of the same predicate. A row whose
     * {@code expiresAt}/{@code validTo} is in the past is no longer in effect, and a row whose
     * {@code validFrom} is still in the future has not started. The row stays in the store — the
     * decay sweep owns its lifecycle state — and only this read excludes it. {@code now} is a query
     * parameter rather than the database clock so the rule is testable without sleeping.</p>
     */
    @Query("""
            SELECT memory FROM AgentMemory memory
            WHERE memory.ownerKind = :ownerKind
              AND memory.principalId = :principalId
              AND memory.lifecycleState = :lifecycleState
              AND memory.deletedAt IS NULL
              AND memory.injectable = true
              AND (memory.validFrom IS NULL OR memory.validFrom <= :now)
              AND (memory.validTo IS NULL OR memory.validTo > :now)
              AND (memory.expiresAt IS NULL OR memory.expiresAt > :now)
            ORDER BY memory.pinned DESC, memory.updatedAt DESC
            """)
    List<AgentMemory> findInjectableAgentMemories(
            @Param("ownerKind") String ownerKind,
            @Param("principalId") UUID principalId,
            @Param("lifecycleState") String lifecycleState,
            @Param("now") Instant now);

    /** The data subject's own {@code user} partition. */
    @Query("""
            SELECT memory FROM AgentMemory memory
            WHERE memory.ownerKind = :ownerKind
              AND memory.userId = :userId
              AND memory.lifecycleState = :lifecycleState
              AND memory.deletedAt IS NULL
              AND memory.injectable = true
              AND (memory.validFrom IS NULL OR memory.validFrom <= :now)
              AND (memory.validTo IS NULL OR memory.validTo > :now)
              AND (memory.expiresAt IS NULL OR memory.expiresAt > :now)
            ORDER BY memory.pinned DESC, memory.updatedAt DESC
            """)
    List<AgentMemory> findInjectableUserMemories(
            @Param("ownerKind") String ownerKind,
            @Param("userId") UUID userId,
            @Param("lifecycleState") String lifecycleState,
            @Param("now") Instant now);

    /** One Agent's rows for one verified acting user. */
    @Query("""
            SELECT memory FROM AgentMemory memory
            WHERE memory.ownerKind = :ownerKind
              AND memory.principalId = :principalId
              AND memory.subjectUserId = :subjectUserId
              AND memory.lifecycleState = :lifecycleState
              AND memory.deletedAt IS NULL
              AND memory.injectable = true
              AND (memory.validFrom IS NULL OR memory.validFrom <= :now)
              AND (memory.validTo IS NULL OR memory.validTo > :now)
              AND (memory.expiresAt IS NULL OR memory.expiresAt > :now)
            ORDER BY memory.pinned DESC, memory.updatedAt DESC
            """)
    List<AgentMemory> findInjectableAgentUserMemories(
            @Param("ownerKind") String ownerKind,
            @Param("principalId") UUID principalId,
            @Param("subjectUserId") UUID subjectUserId,
            @Param("lifecycleState") String lifecycleState,
            @Param("now") Instant now);

    /**
     * The archive view: the same ordering but <b>including</b> soft-deleted rows, so the API
     * can show what was archived (and only the API: injection keeps using the live-only finder above).
     * Candidates stay excluded by the status filter — they are invisible to every listing.
     */
    List<AgentMemory> findByOwnerKindAndPrincipalIdAndLifecycleStateOrderByPinnedDescUpdatedAtDesc(
            String ownerKind, UUID principalId, String lifecycleState);

    /** Subject-checked lookup for "forget"/"update" — an id of another principal is unreachable. */
    Optional<AgentMemory> findByIdAndOwnerKindAndPrincipalIdAndDeletedAtIsNull(
            UUID id, String ownerKind, UUID principalId);
}
