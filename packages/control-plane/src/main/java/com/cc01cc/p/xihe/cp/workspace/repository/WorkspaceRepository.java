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

    /**
     * PLAN-0610 W4b: the create-idempotency lookup is keyed by the key only; the caller checks that
     * the caller still owns the workspace (the {@code WS_OWNER} binding) — {@code workspaces.owner_id}
     * no longer exists.
     */
    Optional<Workspace> findByCreateIdempotencyKeyAndDeletedAtIsNull(String createIdempotencyKey);

    /**
     * PLAN-0610 W3-3: the membership fact is the workspace-scope role binding now, so the
     * "workspaces I belong to" list reads {@code grant_preset_bindings} instead of the legacy
     * {@code workspace_users} join. A membership granted through {@code PUT /api/v1/bindings}
     * therefore shows up immediately; through the old join it would only appear after the
     * transitional mirror ran (and {@code workspace_users} is dropped in V89).
     */
    @Query("select w from Workspace w where w.deletedAt is null and exists ("
            + "select 1 from GrantPresetBinding b where b.subjectType = 'user'"
            + " and b.subjectId = :userId and b.scopeType = 'workspace' and b.scopeId = w.id)"
            + " order by w.createdAt asc")
    List<Workspace> findActiveByMemberBinding(@Param("userId") UUID userId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select w from Workspace w where w.id = :id and w.deletedAt is null")
    Optional<Workspace> findByIdForUpdate(@Param("id") UUID id);
}
