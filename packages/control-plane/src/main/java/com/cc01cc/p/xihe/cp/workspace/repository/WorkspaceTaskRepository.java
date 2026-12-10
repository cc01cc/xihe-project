package com.cc01cc.p.xihe.cp.workspace.repository;

import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceTask;
import tools.jackson.databind.JsonNode;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * task-1649: workspace task reads and revision-guarded writes.
 *
 * <p>No read-modify-save mutation path is exposed: details and lifecycle changes both compare the
 * stored revision in the UPDATE itself, so a stale client view cannot overwrite a newer row.</p>
 */
public interface WorkspaceTaskRepository extends JpaRepository<WorkspaceTask, UUID> {

    List<WorkspaceTask> findByWorkspaceIdOrderByTaskNoAsc(UUID workspaceId);

    List<WorkspaceTask> findByWorkspaceIdAndIdInOrderByTaskNoAsc(
            UUID workspaceId, Collection<UUID> ids);

    Optional<WorkspaceTask> findByIdAndWorkspaceId(UUID id, UUID workspaceId);

    long countByWorkspaceId(UUID workspaceId);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("UPDATE WorkspaceTask t SET "
            + "t.subject = :subject, "
            + "t.description = :description, "
            + "t.acceptanceCriteria = :acceptanceCriteria, "
            + "t.blockedBy = :blockedBy, "
            + "t.refs = :refs, "
            + "t.ownerKind = :ownerKind, "
            + "t.ownerPrincipalId = :ownerPrincipalId, "
            + "t.ownerName = :ownerName, "
            + "t.revision = t.revision + 1, "
            + "t.updatedAt = :now "
            + "WHERE t.id = :id AND t.workspaceId = :workspaceId "
            + "AND t.revision = :expectedRevision")
    int casUpdateDetails(@Param("id") UUID id,
                         @Param("workspaceId") UUID workspaceId,
                         @Param("expectedRevision") long expectedRevision,
                         @Param("subject") String subject,
                         @Param("description") String description,
                         @Param("acceptanceCriteria") String acceptanceCriteria,
                         @Param("blockedBy") JsonNode blockedBy,
                         @Param("refs") JsonNode refs,
                         @Param("ownerKind") String ownerKind,
                         @Param("ownerPrincipalId") UUID ownerPrincipalId,
                         @Param("ownerName") String ownerName,
                         @Param("now") Instant now);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("UPDATE WorkspaceTask t SET "
            + "t.status = :toStatus, "
            + "t.completedByUserId = :completedByUserId, "
            + "t.completedAt = :completedAt, "
            + "t.revision = t.revision + 1, "
            + "t.updatedAt = :now "
            + "WHERE t.id = :id AND t.workspaceId = :workspaceId "
            + "AND t.status = :fromStatus AND t.revision = :expectedRevision")
    int casTransition(@Param("id") UUID id,
                      @Param("workspaceId") UUID workspaceId,
                      @Param("expectedRevision") long expectedRevision,
                      @Param("fromStatus") String fromStatus,
                      @Param("toStatus") String toStatus,
                      @Param("completedByUserId") UUID completedByUserId,
                      @Param("completedAt") Instant completedAt,
                      @Param("now") Instant now);
}
