package com.cc01cc.p.xihe.cp.repository;

import com.cc01cc.p.xihe.cp.entity.CalendarEvent;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * task-1650: owner-scoped calendar reads and revision-guarded lifecycle writes.
 *
 * <p>The workspace busy projection is a separate query from the owner read. It selects only
 * accepted schedule occurrences and never returns title, description, participants, or refs.</p>
 */
public interface CalendarEventRepository extends JpaRepository<CalendarEvent, UUID> {

    List<CalendarEvent> findByOwnerUserIdAndViewKindAndStartsAtLessThanAndEndsAtGreaterThanOrderByStartsAtAsc(
            UUID ownerUserId, String viewKind, Instant toExclusive, Instant fromExclusive);

    List<CalendarEvent> findByOwnerUserIdAndWorkspaceIdAndViewKindAndStartsAtLessThanAndEndsAtGreaterThanOrderByStartsAtAsc(
            UUID ownerUserId, UUID workspaceId, String viewKind,
            Instant toExclusive, Instant fromExclusive);

    List<CalendarEvent> findByWorkspaceIdAndViewKindAndStatusAndStartsAtLessThanAndEndsAtGreaterThanOrderByStartsAtAsc(
            UUID workspaceId, String viewKind, String status,
            Instant toExclusive, Instant fromExclusive);

    Optional<CalendarEvent> findByIdAndOwnerUserId(UUID id, UUID ownerUserId);

    boolean existsByOwnerUserIdAndOccurrenceKey(UUID ownerUserId, String occurrenceKey);

    @Query(value = """
            SELECT EXISTS (
                SELECT 1 FROM scheduled_tasks s
                WHERE s.id = :scheduledTaskId
                  AND s.user_id = :ownerUserId
                  AND (CAST(:workspaceId AS uuid) IS NULL OR s.workspace_id = :workspaceId)
            )
            """, nativeQuery = true)
    boolean existsScheduledTaskOwnedBy(@Param("scheduledTaskId") UUID scheduledTaskId,
                                       @Param("ownerUserId") UUID ownerUserId,
                                       @Param("workspaceId") UUID workspaceId);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("UPDATE CalendarEvent e SET "
            + "e.status = :toStatus, "
            + "e.revision = e.revision + 1, "
            + "e.updatedAt = :now "
            + "WHERE e.id = :id AND e.ownerUserId = :ownerUserId "
            + "AND e.status = :fromStatus AND e.revision = :expectedRevision")
    int casStatus(@Param("id") UUID id,
                  @Param("ownerUserId") UUID ownerUserId,
                  @Param("expectedRevision") long expectedRevision,
                  @Param("fromStatus") String fromStatus,
                  @Param("toStatus") String toStatus,
                  @Param("now") Instant now);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("UPDATE CalendarEvent e SET "
            + "e.startsAt = :startsAt, "
            + "e.endsAt = :endsAt, "
            + "e.timezone = :timezone, "
            + "e.revision = e.revision + 1, "
            + "e.updatedAt = :now "
            + "WHERE e.id = :id AND e.ownerUserId = :ownerUserId "
            + "AND e.status IN ('proposed', 'accepted') AND e.revision = :expectedRevision")
    int casReschedule(@Param("id") UUID id,
                      @Param("ownerUserId") UUID ownerUserId,
                      @Param("expectedRevision") long expectedRevision,
                      @Param("startsAt") Instant startsAt,
                      @Param("endsAt") Instant endsAt,
                      @Param("timezone") String timezone,
                      @Param("now") Instant now);
}
