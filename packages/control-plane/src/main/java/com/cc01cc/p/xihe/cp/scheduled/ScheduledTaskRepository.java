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

/**
 * PLAN-0489 T1.2：{@code scheduled_tasks} 的 CAS 条件更新面（0486 §3）。
 *
 * <p>所有状态转移都是条件更新（认领带 {@code status='scheduled' + next_fire_at}
 * 双前置；回写带 {@code status='firing'} 前置），CAS 失败返回 0 由调用方放弃，
 * 杜绝 check-then-act 竞态。JPQL 绕过 {@code @PreUpdate}，每条更新显式刷新
 * {@code updatedAt}（同 {@code ChatRunRepository} 惯例）；firing 超时判定以
 * {@code updatedAt} 为认领时间（firing 期间无其他写者，最小方案）。</p>
 */
public interface ScheduledTaskRepository extends JpaRepository<ScheduledTask, UUID> {

    /** PLAN-0624 M2: system wake projections, looked up per participant at sync points. */
    java.util.List<ScheduledTask> findByTargetKindAndOrigin(String targetKind, String origin);

    List<ScheduledTask> findByStatusAndNextFireAtBeforeOrderByNextFireAtAsc(
            String status, Instant before);

    /** D-2002: lifecycle disable cancels time sources created by this Agent. */
    @Query("select t from ScheduledTask t where t.agentPrincipalId = :principalId "
            + "and t.status in :statuses")
    List<ScheduledTask> findByAgentPrincipalIdAndStatusIn(
            @Param("principalId") UUID principalId,
            @Param("statuses") Collection<String> statuses);

    /** task-1712: the only due discovery query; disabled and non-scheduled rows are invisible. */
    @Query("select t from ScheduledTask t where t.status = 'scheduled' and t.enabled = true "
            + "and t.nextFireAt < :now order by t.nextFireAt asc")
    List<ScheduledTask> findDueEnabled(@Param("now") Instant now);

    /** T1.4 列表页：workspace 倒序分页（idx_scheduled_tasks_workspace_created_at）。 */
    List<ScheduledTask> findByWorkspaceIdOrderByCreatedAtDesc(UUID workspaceId, Pageable pageable);

    /** T1.4 配额：workspace 总上限计数（活跃态 = scheduled/firing/missed，同 user 部分索引词汇）。 */
    long countByWorkspaceIdAndStatusIn(UUID workspaceId, Collection<String> statuses);

    /** T1.4 配额：principal 二级配额（0486 #9，按 user_id 计，活跃态）。 */
    long countByWorkspaceIdAndUserIdAndStatusIn(UUID workspaceId, UUID userId,
            Collection<String> statuses);

    /*
     * task-163 (DSD-1518 A+C): the quota counts above are origin-blind, so a system projection row
     * (participant wake, V94 `origin='system'`) silently consumes a user slot. The two queries below
     * are the quota predicates the API actually uses: only rows a human/agent CREATED
     * (`origin='user'`) count. The two methods above stay untouched — ScheduledTaskNullabilityTest
     * pins their status-based semantics against the real JPQL, and other readers still use them.
     */
    long countByWorkspaceIdAndStatusInAndOrigin(UUID workspaceId, Collection<String> statuses,
            String origin);

    long countByWorkspaceIdAndUserIdAndStatusInAndOrigin(UUID workspaceId, UUID userId,
            Collection<String> statuses, String origin);

    /*
     * task-163 read faces. Both lists are keyset pages ordered by (created_at DESC, id DESC): the
     * instant alone is not unique (a batch of tasks can be created inside one millisecond), so the id
     * is the tiebreaker the cursor carries. The "*Before" twins exist because a nullable comparison
     * parameter would make the WHERE clause UNKNOWN on the first page (SQL three-valued logic) —
     * the same reason ScheduledTaskNullabilityTest documents for the claim CAS.
     */

    /** task-163 workspace list face: user-created rows of one workspace, first page. */
    List<ScheduledTask> findByWorkspaceIdAndOriginOrderByCreatedAtDescIdDesc(
            UUID workspaceId, String origin, Pageable pageable);

    /** task-163 workspace list face: rows strictly after the cursor. */
    @Query("select t from ScheduledTask t where t.workspaceId = :workspaceId "
            + "and t.origin = :origin and (t.createdAt < :lastCreatedAt "
            + "or (t.createdAt = :lastCreatedAt and t.id < :lastId)) "
            + "order by t.createdAt desc, t.id desc")
    List<ScheduledTask> findWorkspacePageBefore(@Param("workspaceId") UUID workspaceId,
            @Param("origin") String origin,
            @Param("lastCreatedAt") Instant lastCreatedAt,
            @Param("lastId") UUID lastId,
            Pageable pageable);

    /** task-163 aggregate face: user-created rows of the caller's member workspaces, first page. */
    List<ScheduledTask> findByWorkspaceIdInAndOriginOrderByCreatedAtDescIdDesc(
            Collection<UUID> workspaceIds, String origin, Pageable pageable);

    /** task-163 aggregate face: rows strictly after the cursor. */
    @Query("select t from ScheduledTask t where t.workspaceId in :workspaceIds "
            + "and t.origin = :origin and (t.createdAt < :lastCreatedAt "
            + "or (t.createdAt = :lastCreatedAt and t.id < :lastId)) "
            + "order by t.createdAt desc, t.id desc")
    List<ScheduledTask> findWorkspacesPageBefore(@Param("workspaceIds") Collection<UUID> workspaceIds,
            @Param("origin") String origin,
            @Param("lastCreatedAt") Instant lastCreatedAt,
            @Param("lastId") UUID lastId,
            Pageable pageable);

    /**
     * task-163 session face: rows whose {@code target_session_id} is this session, in BOTH origins —
     * the session view is where a system wake projection belongs (it is not listable to the UI's
     * automation tab, which is origin='user' only, V94:13-14).
     */
    List<ScheduledTask> findByTargetSessionIdOrderByCreatedAtDescIdDesc(UUID targetSessionId,
            Pageable pageable);

    /** task-163 session face: rows strictly after the cursor (any origin, see above). */
    @Query("select t from ScheduledTask t where t.targetSessionId = :targetSessionId "
            + "and (t.createdAt < :lastCreatedAt "
            + "or (t.createdAt = :lastCreatedAt and t.id < :lastId)) "
            + "order by t.createdAt desc, t.id desc")
    List<ScheduledTask> findTargetSessionPageBefore(@Param("targetSessionId") UUID targetSessionId,
            @Param("lastCreatedAt") Instant lastCreatedAt,
            @Param("lastId") UUID lastId,
            Pageable pageable);

    /**
     * PLAN-0489 T1.5 事件面：与 {@link #expireDueOnceTasks} 同谓词的受影响
     * distinct workspace_id 收集——update 前查询（同参数同一谓词，行只可能离开
     * 集合不可能进入，查询集恒为实际更新行的超集，粗粒度失效事件多发无害）。
     */
    @Query("select distinct t.workspaceId from ScheduledTask t where t.status = 'scheduled' "
            + "and t.triggerKind = 'delay_once' and t.expiresAt is not null and t.expiresAt <= :now")
    List<UUID> findExpiringWorkspaceIds(@Param("now") Instant now);

    /**
     * PLAN-0489 §过期扫描：delay_once 超过 expires_at（同轮扫描先于 missed 判定，
     * 0486 §2 优先级）。
     */
    @Modifying
    @Transactional
    @Query("update ScheduledTask t set t.status = 'expired', t.enabled = false, "
            + "t.updatedAt = CURRENT_INSTANT "
            + "where t.status = 'scheduled' and t.triggerKind = 'delay_once' "
            + "and t.expiresAt is not null and t.expiresAt <= :now")
    int expireDueOnceTasks(@Param("now") Instant now);

    /**
     * Legacy time-source stall marker. task-1712 no longer calls it from the scanner; it remains
     * only because the nullability contract pins this predicate against the real JPQL.
     *
     * @deprecated retain only for the nullability contract; production uses
     *     {@link #expireDueOnceTasks(Instant)} and the trigger-bus path.
     */
    @Deprecated
    @Modifying
    @Transactional
    @Query("update ScheduledTask t set t.status = 'missed', t.missedReason = :reason, "
            + "t.missedCount = t.missedCount + 1, t.lastMissedAt = :now, t.enabled = false, "
            + "t.updatedAt = CURRENT_INSTANT "
            + "where t.status = :expected and t.nextFireAt < :cutoff")
    int markOverdueMissed(@Param("expected") String expected,
                          @Param("cutoff") Instant cutoff,
                          @Param("reason") String reason,
                          @Param("now") Instant now);

    /**
     * Legacy name kept only for the nullability contract. task-1712's production claim is
     * {@link #claimDueByNextFireAt(UUID, Instant)}: it is a CAS on the time-source row without
     * borrowing the retired {@code firing} action state.
     *
     * @deprecated production uses {@link #claimDueByNextFireAt(UUID, Instant)}; retain only
     *     for the nullability contract.
     */
    @Deprecated
    @Modifying
    @Transactional
    @Query("update ScheduledTask t set t.updatedAt = CURRENT_INSTANT "
            + "where t.id = :id and t.status = 'scheduled' and t.nextFireAt = :expectedNextFire")
    int claimToFiring(@Param("id") UUID id, @Param("expectedNextFire") Instant expectedNextFire);

    /**
     * task-1712 due CAS: update the row's timestamp while it still has the scanned
     * {@code next_fire_at}. The row lock is held until the occurrence/event transaction commits;
     * no action state is written.
     */
    @Modifying
    @Transactional
    @Query("update ScheduledTask t set t.updatedAt = CURRENT_INSTANT "
            + "where t.id = :id and t.status = 'scheduled' and t.enabled = true "
            + "and t.nextFireAt = :expectedNextFire")
    int claimDueByNextFireAt(@Param("id") UUID id,
                             @Param("expectedNextFire") Instant expectedNextFire);

    /**
     * task-1712: advance a claimed time source. The status set admits the scanner's
     * {@code scheduled} row and the API rerun's within-transaction {@code firing} claim.
     */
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

    /** task-1712: a one-shot time source reaches its terminal state after the event is written. */
    @Modifying
    @Transactional
    @Query("update ScheduledTask t set t.status = 'completed', t.enabled = false, "
            + "t.updatedAt = CURRENT_INSTANT "
            + "where t.id = :id and t.status in :expectedStatuses "
            + "and t.nextFireAt = :expectedNextFire")
    int completeDue(@Param("id") UUID id,
                    @Param("expectedStatuses") Collection<String> expectedStatuses,
                    @Param("expectedNextFire") Instant expectedNextFire);

    /** task-1712: a cron expression with no future occurrence terminalizes the time source. */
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

    /**
     * 用户处置补跑（rerun）：missed/expired→firing 认领（T1.4 API 使用）。
     * missed 计数随处置清零（0486 E1：missed_count=连续 missed 轮次，处置清零）。
     */
    @Modifying
    @Transactional
    @Query("update ScheduledTask t set t.status = 'firing', t.missedCount = 0, "
            + "t.enabled = true, t.updatedAt = CURRENT_INSTANT "
            + "where t.id = :id and t.status in :expectedStatuses")
    int claimForRerun(@Param("id") UUID id,
                      @Param("expectedStatuses") Collection<String> expectedStatuses);

    /** 用户处置推迟（postpone）：missed/expired/scheduled→scheduled，missed 计数清零（0486 §2）。 */
    @Modifying
    @Transactional
    @Query("update ScheduledTask t set t.status = 'scheduled', t.nextFireAt = :at, "
            + "t.missedCount = 0, t.missedReason = null, t.lastMissedAt = null, t.enabled = true, "
            + "t.updatedAt = CURRENT_INSTANT where t.id = :id and t.status in :expectedStatuses")
    int postponeToScheduled(@Param("id") UUID id,
                            @Param("expectedStatuses") Collection<String> expectedStatuses,
                            @Param("at") Instant at);

    /**
     * 用户处置移除/删除：→ cancelled；missed_count 随行清零
     * （0486 §2 remove 语义；missed_reason/last_missed_at 保留为历史痕迹）。
     */
    @Modifying
    @Transactional
    @Query("update ScheduledTask t set t.status = 'cancelled', t.cancelReason = :reason, "
            + "t.missedCount = 0, t.enabled = false, t.updatedAt = CURRENT_INSTANT "
            + "where t.id = :id and t.status in :expectedStatuses")
    int markCancelled(@Param("id") UUID id,
                      @Param("expectedStatuses") Collection<String> expectedStatuses,
                      @Param("reason") String reason);
}
