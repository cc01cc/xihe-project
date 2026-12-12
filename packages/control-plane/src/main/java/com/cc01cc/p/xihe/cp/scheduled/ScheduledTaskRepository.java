package com.cc01cc.p.xihe.cp.scheduled;

import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.UUID;

public interface ScheduledTaskRepository extends JpaRepository<ScheduledTask, UUID> {
    java.util.List<ScheduledTask> findByTargetKindAndOrigin(String targetKind, String origin);
    List<ScheduledTask> findByStatusAndNextFireAtBeforeOrderByNextFireAtAsc(
            String status, Instant before);
    @Query("select t from ScheduledTask t where t.agentPrincipalId = :principalId "
            + "and t.status in :statuses")
    List<ScheduledTask> findByAgentPrincipalIdAndStatusIn(
            @Param("principalId") UUID principalId,
            @Param("statuses") Collection<String> statuses);
    @Query("select t from ScheduledTask t where t.status = 'scheduled' and t.enabled = true "
            + "and t.nextFireAt < :now order by t.nextFireAt asc")
    List<ScheduledTask> findDueEnabled(@Param("now") Instant now);
    List<ScheduledTask> findByWorkspaceIdOrderByCreatedAtDesc(UUID workspaceId, Pageable pageable);
    long countByWorkspaceIdAndStatusIn(UUID workspaceId, Collection<String> statuses);
    long countByWorkspaceIdAndUserIdAndStatusIn(UUID workspaceId, UUID userId,
            Collection<String> statuses);
    long countByWorkspaceIdAndStatusInAndOrigin(UUID workspaceId, Collection<String> statuses,
            String origin);
    long countByWorkspaceIdAndUserIdAndStatusInAndOrigin(UUID workspaceId, UUID userId,
            Collection<String> statuses, String origin);
    List<ScheduledTask> findByWorkspaceIdAndOriginOrderByCreatedAtDescIdDesc(
            UUID workspaceId, String origin, Pageable pageable);
    @Query("select t from ScheduledTask t where t.workspaceId = :workspaceId "
            + "and t.origin = :origin and (t.createdAt < :lastCreatedAt "
            + "or (t.createdAt = :lastCreatedAt and t.id < :lastId)) "
            + "order by t.createdAt desc, t.id desc")
    List<ScheduledTask> findWorkspacePageBefore(@Param("workspaceId") UUID workspaceId,
            @Param("origin") String origin,
            @Param("lastCreatedAt") Instant lastCreatedAt,
            @Param("lastId") UUID lastId,
            Pageable pageable);
    List<ScheduledTask> findByWorkspaceIdInAndOriginOrderByCreatedAtDescIdDesc(
            Collection<UUID> workspaceIds, String origin, Pageable pageable);
    @Query("select t from ScheduledTask t where t.workspaceId in :workspaceIds "
            + "and t.origin = :origin and (t.createdAt < :lastCreatedAt "
            + "or (t.createdAt = :lastCreatedAt and t.id < :lastId)) "
            + "order by t.createdAt desc, t.id desc")
    List<ScheduledTask> findWorkspacesPageBefore(@Param("workspaceIds") Collection<UUID> workspaceIds,
            @Param("origin") String origin,
            @Param("lastCreatedAt") Instant lastCreatedAt,
            @Param("lastId") UUID lastId,
            Pageable pageable);
    List<ScheduledTask> findByTargetSessionIdOrderByCreatedAtDescIdDesc(UUID targetSessionId,
            Pageable pageable);
    @Query("select t from ScheduledTask t where t.targetSessionId = :targetSessionId "
            + "and (t.createdAt < :lastCreatedAt "
            + "or (t.createdAt = :lastCreatedAt and t.id < :lastId)) "
            + "order by t.createdAt desc, t.id desc")
    List<ScheduledTask> findTargetSessionPageBefore(@Param("targetSessionId") UUID targetSessionId,
            @Param("lastCreatedAt") Instant lastCreatedAt,
            @Param("lastId") UUID lastId,
            Pageable pageable);
    @Query("select distinct t.workspaceId from ScheduledTask t where t.status = 'scheduled' "
            + "and t.triggerKind = 'delay_once' and t.expiresAt is not null and t.expiresAt <= :now")
    List<UUID> findExpiringWorkspaceIds(@Param("now") Instant now);
    @Modifying
    @Transactional
    @Query("update ScheduledTask t set t.status = 'expired', t.enabled = false, "
            + "t.updatedAt = CURRENT_INSTANT "
            + "where t.status = 'scheduled' and t.triggerKind = 'delay_once' "
            + "and t.expiresAt is not null and t.expiresAt <= :now")
    int expireDueOnceTasks(@Param("now") Instant now);
    @Modifying
    @Transactional
    @Query("update ScheduledTask t set t.updatedAt = CURRENT_INSTANT "
            + "where t.id = :id and t.status = 'scheduled' and t.enabled = true "
            + "and t.nextFireAt = :expectedNextFire")
    int claimDueByNextFireAt(@Param("id") UUID id,
                             @Param("expectedNextFire") Instant expectedNextFire);
    @Modifying
    @Transactional
    @Query("update ScheduledTask t set t.status = 'scheduled', t.nextFireAt = :nextFireAt, "
            + "t.enabled = true, t.updatedAt = CURRENT_INSTANT "
            + "where t.id = :id and t.status in :expectedStatuses "
            + "and t.nextFireAt = :expectedNextFire")
    int rescheduleDue(@Param("id") UUID id,
                      @Param("expectedStatuses") Collection<String> expectedStatuses,
                      @Param("expectedNextFire") Instant expectedNextFire,
                      @Param("nextFireAt") Instant nextFireAt);
    @Modifying
    @Transactional
    @Query("update ScheduledTask t set t.status = 'completed', t.enabled = false, "
            + "t.updatedAt = CURRENT_INSTANT "
            + "where t.id = :id and t.status in :expectedStatuses "
            + "and t.nextFireAt = :expectedNextFire")
    int completeDue(@Param("id") UUID id,
                    @Param("expectedStatuses") Collection<String> expectedStatuses,
                    @Param("expectedNextFire") Instant expectedNextFire);
    @Modifying
    @Transactional
    @Query("update ScheduledTask t set t.status = 'cancelled', t.cancelReason = :reason, "
            + "t.enabled = false, t.updatedAt = CURRENT_INSTANT "
            + "where t.id = :id and t.status in :expectedStatuses "
            + "and t.nextFireAt = :expectedNextFire")
    int cancelDue(@Param("id") UUID id,
                  @Param("expectedStatuses") Collection<String> expectedStatuses,
                  @Param("expectedNextFire") Instant expectedNextFire,
                  @Param("reason") String reason);
    @Modifying
    @Transactional
    @Query("update ScheduledTask t set t.status = 'firing', t.missedCount = 0, "
            + "t.enabled = true, t.updatedAt = CURRENT_INSTANT "
            + "where t.id = :id and t.status in :expectedStatuses")
    int claimForRerun(@Param("id") UUID id,
                      @Param("expectedStatuses") Collection<String> expectedStatuses);
    @Modifying
    @Transactional
    @Query("update ScheduledTask t set t.status = 'scheduled', t.nextFireAt = :at, "
            + "t.missedCount = 0, t.missedReason = null, t.lastMissedAt = null, t.enabled = true, "
            + "t.updatedAt = CURRENT_INSTANT where t.id = :id and t.status in :expectedStatuses")
    int postponeToScheduled(@Param("id") UUID id,
                            @Param("expectedStatuses") Collection<String> expectedStatuses,
                            @Param("at") Instant at);
    @Modifying
    @Transactional
    @Query("update ScheduledTask t set t.status = 'cancelled', t.cancelReason = :reason, "
            + "t.missedCount = 0, t.enabled = false, t.updatedAt = CURRENT_INSTANT "
            + "where t.id = :id and t.status in :expectedStatuses")
    int markCancelled(@Param("id") UUID id,
                      @Param("expectedStatuses") Collection<String> expectedStatuses,
                      @Param("reason") String reason);
}
