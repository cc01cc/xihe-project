package com.cc01cc.p.xihe.cp.operation.repository;

import com.cc01cc.p.xihe.cp.operation.entity.WorkspaceJob;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface WorkspaceJobRepository extends JpaRepository<WorkspaceJob, UUID> {
    Optional<WorkspaceJob> findByToolCallId(UUID toolCallId);
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select j from WorkspaceJob j where j.id = :id")
    Optional<WorkspaceJob> findByIdForUpdate(@Param("id") UUID id);
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select j from WorkspaceJob j where j.toolCallId = :toolCallId")
    Optional<WorkspaceJob> findByToolCallIdForUpdate(@Param("toolCallId") UUID toolCallId);
    List<WorkspaceJob> findByWorkspaceIdOrderByCreatedAtDesc(UUID workspaceId);
    Optional<WorkspaceJob> findByUserIdAndSessionIdAndIdempotencyKey(
            UUID userId, UUID sessionId, String idempotencyKey);
    @Query("select j from WorkspaceJob j where j.userId = :userId "
            + "and j.workspaceId = :workspaceId and j.sessionId is null "
            + "and j.idempotencyKey = :idempotencyKey")
    Optional<WorkspaceJob> findSessionLessByKey(@Param("userId") UUID userId,
                                                @Param("workspaceId") UUID workspaceId,
                                                @Param("idempotencyKey") String idempotencyKey);
    boolean existsByWorkspaceIdAndStatusIn(UUID workspaceId, Collection<String> status);
    List<WorkspaceJob> findByWorkspaceIdAndStatusInOrderByCreatedAtAsc(
            UUID workspaceId, Collection<String> status);
    List<WorkspaceJob> findByStatusAndCreatedAtAfter(String status, Instant createdAfter);
    List<WorkspaceJob> findByScopeAndRunIdAndStatusIn(
            String scope, UUID runId, Collection<String> status);
    List<WorkspaceJob> findByScopeAndSessionIdAndStatusIn(
            String scope, UUID sessionId, Collection<String> status);
    List<WorkspaceJob> findByScopeAndWorkspaceIdAndStatusIn(
            String scope, UUID workspaceId, Collection<String> status);
    List<WorkspaceJob> findByRunIdOrderByCreatedAtAsc(UUID runId);
}
