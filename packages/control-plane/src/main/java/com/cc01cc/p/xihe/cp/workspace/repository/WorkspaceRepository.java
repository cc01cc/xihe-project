package com.cc01cc.p.xihe.cp.workspace.repository;

import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.JpaRepository;
import java.util.UUID;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import com.cc01cc.p.xihe.cp.workspace.entity.Workspace;
import java.util.List;
import java.util.Optional;

public interface WorkspaceRepository extends JpaRepository<Workspace, UUID> {
    Optional<Workspace> findByIdAndDeletedAtIsNull(UUID id);
    Optional<Workspace> findByCreateIdempotencyKeyAndDeletedAtIsNull(String createIdempotencyKey);
    @Query("select w from Workspace w where w.deletedAt is null and exists ("
            + "select 1 from GrantPresetBinding b where b.subjectType = 'user'"
            + " and b.subjectId = :userId and b.scopeType = 'workspace' and b.scopeId = w.id)"
            + " order by w.createdAt asc")
    List<Workspace> findActiveByMemberBinding(@Param("userId") UUID userId);
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select w from Workspace w where w.id = :id and w.deletedAt is null")
    Optional<Workspace> findByIdForUpdate(@Param("id") UUID id);
}
