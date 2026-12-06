package com.cc01cc.p.xihe.cp.calendar;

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

    @Query("""
            SELECT e FROM CalendarEvent e
            WHERE e.viewKind = :viewKind
              AND e.startsAt < :toExclusive
              AND e.endsAt > :fromExclusive
              AND (:subjectUserId IS NULL
                OR e.subjectUserId = :subjectUserId
                OR (e.subjectUserId IS NULL AND e.ownerUserId = :subjectUserId))
            ORDER BY e.startsAt ASC
            """)
    List<CalendarEvent> findVisibleToUser(
            @Param("subjectUserId") UUID subjectUserId,
            @Param("viewKind") String viewKind,
            @Param("toExclusive") Instant toExclusive,
            @Param("fromExclusive") Instant fromExclusive);

    @Query("""
            SELECT e FROM CalendarEvent e
            WHERE e.workspaceId = :workspaceId
              AND e.viewKind = :viewKind
              AND e.startsAt < :toExclusive
              AND e.endsAt > :fromExclusive
              AND (:subjectUserId IS NULL
                OR e.subjectUserId = :subjectUserId
                OR (e.subjectUserId IS NULL AND e.ownerUserId = :subjectUserId))
            ORDER BY e.startsAt ASC
            """)
    List<CalendarEvent> findVisibleToUserInWorkspace(
            @Param("subjectUserId") UUID subjectUserId,
            @Param("workspaceId") UUID workspaceId,
            @Param("viewKind") String viewKind,
            @Param("toExclusive") Instant toExclusive,
            @Param("fromExclusive") Instant fromExclusive);

    @Query("""
            SELECT e FROM CalendarEvent e
            WHERE e.calendarId = :calendarId
              AND e.viewKind = :viewKind
              AND e.startsAt < :toExclusive
              AND e.endsAt > :fromExclusive
            ORDER BY e.startsAt ASC
            """)
    List<CalendarEvent> findVisibleInCalendar(
            @Param("calendarId") UUID calendarId,
            @Param("viewKind") String viewKind,
            @Param("toExclusive") Instant toExclusive,
            @Param("fromExclusive") Instant fromExclusive);

    @Query("""
            SELECT e FROM CalendarEvent e
            WHERE e.calendarId IN :calendarIds
              AND e.viewKind = :viewKind
              AND e.startsAt < :toExclusive
              AND e.endsAt > :fromExclusive
            ORDER BY e.startsAt ASC
            """)
    List<CalendarEvent> findSubscribedInCalendars(
            @Param("calendarIds") List<UUID> calendarIds,
            @Param("viewKind") String viewKind,
            @Param("toExclusive") Instant toExclusive,
            @Param("fromExclusive") Instant fromExclusive);

    List<CalendarEvent> findByWorkspaceIdAndViewKindAndStatusAndStartsAtLessThanAndEndsAtGreaterThanOrderByStartsAtAsc(
            UUID workspaceId, String viewKind, String status,
            Instant toExclusive, Instant fromExclusive);

    @Query("""
            SELECT e FROM CalendarEvent e
            WHERE e.id = :id
              AND (:subjectUserId IS NULL
                OR e.subjectUserId = :subjectUserId
                OR (e.subjectUserId IS NULL AND e.ownerUserId = :subjectUserId))
            """)
    Optional<CalendarEvent> findVisibleToUserById(
            @Param("id") UUID id,
            @Param("subjectUserId") UUID subjectUserId);

    @Query("""
            SELECT CASE WHEN count(e) > 0 THEN true ELSE false END
            FROM CalendarEvent e
            WHERE e.calendarId = :calendarId
              AND e.occurrenceKey = :occurrenceKey
              AND COALESCE(e.subjectUserId, e.ownerUserId) = :partitionUserId
            """)
    boolean existsByCalendarPartition(
            @Param("calendarId") UUID calendarId,
            @Param("partitionUserId") UUID partitionUserId,
            @Param("occurrenceKey") String occurrenceKey);

    /**
     * task-2022: Agent lifecycle disable needs the Agent-created events that can still carry a
     * live reminder. Read-only and additive; it selects ids only, so the calendar business row
     * (visibility, participants, partition) is never copied into the reminder domain.
     */
    @Query("""
            SELECT e.id FROM CalendarEvent e
            WHERE e.createdByAgentPrincipalId = :agentPrincipalId
              AND e.status IN ('proposed', 'accepted')
              AND e.startsAt > :now
            ORDER BY e.startsAt ASC
            """)
    List<UUID> findLiveIdsByCreatedByAgentPrincipalId(
            @Param("agentPrincipalId") UUID agentPrincipalId,
            @Param("now") Instant now);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("UPDATE CalendarEvent e SET "
            + "e.status = :toStatus, "
            + "e.revision = e.revision + 1, "
            + "e.updatedAt = :now "
            + "WHERE e.id = :id "
            + "AND (:subjectUserId IS NULL "
            + "  OR e.subjectUserId = :subjectUserId "
            + "  OR (e.subjectUserId IS NULL AND e.ownerUserId = :subjectUserId)) "
            + "AND e.status = :fromStatus AND e.revision = :expectedRevision")
    int casStatus(@Param("id") UUID id,
                  @Param("subjectUserId") UUID subjectUserId,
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
            + "WHERE e.id = :id "
            + "AND (:subjectUserId IS NULL "
            + "  OR e.subjectUserId = :subjectUserId "
            + "  OR (e.subjectUserId IS NULL AND e.ownerUserId = :subjectUserId)) "
            + "AND e.status IN ('proposed', 'accepted') AND e.revision = :expectedRevision")
    int casReschedule(@Param("id") UUID id,
                      @Param("subjectUserId") UUID subjectUserId,
                      @Param("expectedRevision") long expectedRevision,
                      @Param("startsAt") Instant startsAt,
                      @Param("endsAt") Instant endsAt,
                      @Param("timezone") String timezone,
                      @Param("now") Instant now);
}
