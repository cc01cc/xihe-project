package com.cc01cc.p.xihe.cp.chat.repository;

import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

public interface ChatRunRepository extends JpaRepository<ChatRun, UUID> {
    boolean existsBySessionId(String sessionId);
    boolean existsBySessionIdAndStatusIn(String sessionId, Collection<String> statuses);
    long countBySessionIdAndStatusIn(String sessionId, Collection<String> statuses);
    boolean existsByWorkspaceIdAndStatusIn(String workspaceId, Collection<String> statuses);
    boolean existsBySessionIdAndLeaseOwnerIsNotNullAndLeaseExpiresAtAfter(String sessionId, Instant after);
    @Query("select max(r.leaseExpiresAt) from ChatRun r where r.sessionId = :sessionId "
            + "and r.leaseOwner is not null and r.leaseExpiresAt > :after")
    Instant findLatestLeaseExpiryAfter(
            @Param("sessionId") String sessionId, @Param("after") Instant after);
    List<ChatRun> findBySessionIdInAndStatusIn(Collection<String> sessionIds, Collection<String> statuses);
    List<String> ACTIVE_LEASE_STATUSES = List.of(
            "accepted", "queued", "running", "streaming", "awaiting_approval", "awaiting_child",
            "dispatching");
    List<String> TERMINAL_STATUSES = List.of(
            "succeeded", "failed", "partial", "ambiguous", "cancelled");
    @Query("select r.id from ChatRun r where r.status in :statuses")
    List<UUID> findIdsByStatusIn(@Param("statuses") Collection<String> statuses);
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    @Query(value = "UPDATE chat_runs SET context_fingerprint = CAST(:fingerprint AS jsonb), "
            + "updated_at = CURRENT_TIMESTAMP "
            + "WHERE id = :runId AND context_fingerprint IS NULL", nativeQuery = true)
    int recordContextFingerprint(@Param("runId") UUID runId, @Param("fingerprint") String fingerprint);
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    @Query(value = "UPDATE chat_runs SET rag_context = CAST(:ragContext AS jsonb), "
            + "updated_at = CURRENT_TIMESTAMP "
            + "WHERE id = :runId AND rag_context IS NULL", nativeQuery = true)
    int recordRagContext(@Param("runId") UUID runId, @Param("ragContext") String ragContext);
    Optional<ChatRun> findByUserIdAndSessionIdAndIdempotencyKey(
            String userId, String sessionId, String idempotencyKey);
    Optional<ChatRun> findByUserIdAndIdempotencyKeyAndOrigin(
            String userId, String idempotencyKey, String origin);
    List<ChatRun> findBySessionIdAndStatusIn(String sessionId, Collection<String> statuses);
    @Query("select r from ChatRun r where r.agentPrincipalId = :principalId and r.status in :statuses")
    List<ChatRun> findByAgentPrincipalIdAndStatusIn(@Param("principalId") UUID principalId,
                                                    @Param("statuses") Collection<String> statuses);
    List<ChatRun> findBySessionIdOrderByCreatedAtDescIdDesc(String sessionId, Pageable pageable);
    Optional<ChatRun> findFirstBySessionIdOrderByCreatedAtDescIdDesc(String sessionId);
    boolean existsByParentRunIdAndAgentPrincipalId(String parentRunId, UUID agentPrincipalId);
    List<ChatRun> findBySessionIdAndStatusNotInOrderByCreatedAtDescIdDesc(
            String sessionId, Collection<String> statuses);
    List<ChatRun> findBySessionIdAndStatusInOrderByTerminalAtDescIdDesc(
            String sessionId, Collection<String> statuses, Pageable pageable);
    @Modifying
    @Transactional
    @Query("update ChatRun r set r.status = :status, r.terminalOutcome = :outcome, "
            + "r.errorCode = :errorCode, r.errorDetail = :errorDetail, "
            + "r.tokenCount = :tokenCount, r.assistantChars = :assistantChars "
            + "where r.id = :id and r.status in :expectedStatuses")
    int transition(
            @Param("id") UUID id,
            @Param("expectedStatuses") Collection<String> expectedStatuses,
            @Param("status") String status,
            @Param("outcome") String outcome,
            @Param("errorCode") String errorCode,
            @Param("errorDetail") String errorDetail,
            @Param("tokenCount") int tokenCount,
            @Param("assistantChars") int assistantChars);
    @Modifying
    @Transactional
    @Query("update ChatRun r set r.status = 'queued', r.leaseOwner = :owner, "
            + "r.leaseExpiresAt = :expiresAt, r.updatedAt = CURRENT_INSTANT "
            + "where r.id = :id and r.status in :expectedStatuses")
    int parkRun(@Param("id") UUID id,
                @Param("expectedStatuses") Collection<String> expectedStatuses,
                @Param("owner") String owner,
                @Param("expiresAt") Instant expiresAt);
    @Modifying
    @Transactional
    @Query("update ChatRun r set r.status = 'running', r.leaseOwner = :owner, "
            + "r.leaseExpiresAt = :expiresAt, r.updatedAt = CURRENT_INSTANT "
            + "where r.id = :id and r.status = 'queued'")
    int resumeQueuedRun(@Param("id") UUID id,
                        @Param("owner") String owner,
                        @Param("expiresAt") Instant expiresAt);
    @Modifying
    @Transactional
    @Query("update ChatRun r set r.status = :status, r.terminalOutcome = :outcome, "
            + "r.errorCode = :errorCode, r.errorDetail = :errorDetail, "
            + "r.tokenCount = :tokenCount, r.assistantChars = :assistantChars, "
            + "r.terminalAt = :terminalAt, r.updatedAt = CURRENT_INSTANT "
            + "where r.id = :id and r.status in :expectedStatuses")
    int terminalTransition(
            @Param("id") UUID id,
            @Param("expectedStatuses") Collection<String> expectedStatuses,
            @Param("status") String status,
            @Param("outcome") String outcome,
            @Param("errorCode") String errorCode,
            @Param("errorDetail") String errorDetail,
            @Param("tokenCount") int tokenCount,
            @Param("assistantChars") int assistantChars,
            @Param("terminalAt") Instant terminalAt);
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select r from ChatRun r where r.id = :id")
    Optional<ChatRun> findByIdForUpdate(@Param("id") UUID id);
    @Query("select r.status from ChatRun r where r.id = :id")
    Optional<String> findStatusById(@Param("id") UUID id);
    @Modifying
    @Transactional
    @Query("update ChatRun r set r.status = 'cancelling', r.updatedAt = CURRENT_INSTANT "
            + "where r.id = :id and r.status in :expectedStatuses")
    int markCancelling(
            @Param("id") UUID id,
            @Param("expectedStatuses") Collection<String> expectedStatuses);
    @Modifying
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    @Query("update ChatRun r set r.leaseOwner = :owner, r.leaseExpiresAt = :expiresAt "
            + "where r.id = :runId and r.status in :activeStatuses "
            + "and (r.leaseOwner = :owner or r.leaseOwner is null or r.leaseExpiresAt < :now)")
    int tryAcquireLease(
            @Param("runId") UUID runId,
            @Param("owner") String owner,
            @Param("expiresAt") Instant expiresAt,
            @Param("now") Instant now,
            @Param("activeStatuses") Collection<String> activeStatuses);
    @Modifying
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    @Query("update ChatRun r set r.leaseOwner = null, r.leaseExpiresAt = null "
            + "where r.id = :runId and r.leaseOwner = :owner")
    int releaseLease(
            @Param("runId") UUID runId,
            @Param("owner") String owner);
    @Query("select r from ChatRun r where r.status in :activeStatuses")
    List<ChatRun> findRecoverableRuns(@Param("activeStatuses") Collection<String> activeStatuses);
    List<ChatRun> findByStatus(String status);
    @Query("select r from ChatRun r where r.status in :statuses "
            + "and (r.leaseOwner is null or r.leaseExpiresAt is null or r.leaseExpiresAt < :staleBefore) "
            + "and r.createdAt < :createdBefore")
    List<ChatRun> findStaleActiveRuns(@Param("statuses") Collection<String> statuses,
            @Param("staleBefore") Instant staleBefore,
            @Param("createdBefore") Instant createdBefore);
    @Query(value = "select r.* from chat_runs r where r.status in (:statuses) "
            + "and not exists (select 1 from run_checkpoints c "
            + "where c.source_run_id = r.id "
            + "and coalesce(nullif(c.root_id, ''), r.workspace_id::text) = r.workspace_id::text "
            + "and c.state in ('captured', 'abnormal-captured'))",
            nativeQuery = true)
    List<ChatRun> findTerminalRunsWithoutPrimaryCheckpoint(@Param("statuses") Collection<String> statuses,
            Pageable pageable);
}
