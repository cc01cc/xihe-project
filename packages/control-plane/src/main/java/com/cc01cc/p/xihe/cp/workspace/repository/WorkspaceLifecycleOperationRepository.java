package com.cc01cc.p.xihe.cp.workspace.repository;

import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceLifecycleOperation;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import java.util.Collection;
import java.util.Optional;
import java.util.UUID;

public interface WorkspaceLifecycleOperationRepository
        extends JpaRepository<WorkspaceLifecycleOperation, UUID> {
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select o from WorkspaceLifecycleOperation o where o.id = :id")
    Optional<WorkspaceLifecycleOperation> findByIdForUpdate(@Param("id") UUID id);
    Optional<WorkspaceLifecycleOperation> findByUserIdAndWorkspaceIdAndIdempotencyKey(
            UUID userId, UUID workspaceId, String idempotencyKey);
    Optional<WorkspaceLifecycleOperation> findFirstByWorkspaceIdOrderByCreatedAtDesc(UUID workspaceId);
    Optional<WorkspaceLifecycleOperation> findFirstByWorkspaceIdAndStatusIn(
            UUID workspaceId, Collection<String> status);
    java.util.List<WorkspaceLifecycleOperation> findByStatusIn(Collection<String> status);
    java.util.List<WorkspaceLifecycleOperation> findByStatusInAndCreatedAtBefore(
            Collection<String> status, java.time.Instant cutoff);
}
