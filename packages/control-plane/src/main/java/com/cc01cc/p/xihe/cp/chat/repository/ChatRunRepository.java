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

    /** PLAN-0645 D45-01: bounded-concurrency admission counts non-terminal Runs under the Session row lock. */
    long countBySessionIdAndStatusIn(String sessionId, Collection<String> statuses);

    boolean existsByWorkspaceIdAndStatusIn(String workspaceId, Collection<String> statuses);

    boolean existsBySessionIdAndLeaseOwnerIsNotNullAndLeaseExpiresAtAfter(String sessionId, Instant after);

    @Query("select max(r.leaseExpiresAt) from ChatRun r where r.sessionId = :sessionId "
            + "and r.leaseOwner is not null and r.leaseExpiresAt > :after")
    Instant findLatestLeaseExpiryAfter(
            @Param("sessionId") String sessionId, @Param("after") Instant after);

    List<ChatRun> findBySessionIdInAndStatusIn(Collection<String> sessionIds, Collection<String> statuses);

    /**
     * task-1232 (D-1958): {@code awaiting_child} is an in-flight status — a parent suspended on a
     * spawned child is cancellable, lease-owning, admission-counted and projected to the UI as
     * active. Omitting it here is what made a suspended parent look dead to the lease and cancel
     * paths (and unreachable by the restart scan).
     */
    List<String> ACTIVE_LEASE_STATUSES = List.of(
            "accepted", "queued", "running", "streaming", "awaiting_approval", "awaiting_child",
            "dispatching");

    List<String> TERMINAL_STATUSES = List.of(
            "succeeded", "failed", "partial", "ambiguous", "cancelled");

    @Query("select r.id from ChatRun r where r.status in :statuses")
    List<UUID> findIdsByStatusIn(@Param("statuses") Collection<String> statuses);

    /**
     * PLAN-0666 M1b: write the context fingerprint once, at the first dispatch.
     *
     * <p>The {@code context_fingerprint IS NULL} guard makes the write genuinely write-once in the
     * database: a context-overflow re-dispatch of the same run cannot replace the first document
     * (design §2.2; v1 records the first dispatch only). Returns the number of updated rows so the
     * caller can log a no-op without treating it as an error.
     */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    @Query(value = "UPDATE chat_runs SET context_fingerprint = CAST(:fingerprint AS jsonb), "
            + "updated_at = CURRENT_TIMESTAMP "
            + "WHERE id = :runId AND context_fingerprint IS NULL", nativeQuery = true)
    int recordContextFingerprint(@Param("runId") UUID runId, @Param("fingerprint") String fingerprint);

    /**
     * task-1731: freeze the CP-retrieved RAG context once, before the first dispatch.
     *
     * <p>The {@code rag_context IS NULL} guard makes the freeze genuinely write-once: an
     * overflow re-dispatch must send the same context, never a fresh search. Writing
     * {@code null} is not allowed here — "no RAG" is a document ({@code state=disabled}), not
     * an update.</p>
     */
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

    /** PLAN-0352 T1.2：会话删除路径枚举非终态 run（含 cancelling）。 */
    List<ChatRun> findBySessionIdAndStatusIn(String sessionId, Collection<String> statuses);

    /** task-1855: lifecycle disable must cancel/drain every live run of this principal. */
    @Query("select r from ChatRun r where r.agentPrincipalId = :principalId and r.status in :statuses")
    List<ChatRun> findByAgentPrincipalIdAndStatusIn(@Param("principalId") UUID principalId,
                                                    @Param("statuses") Collection<String> statuses);

    /**
     * PLAN-0464 T2.1: read surface behind {@code GET /chat/sessions/{id}/runs}
     * — newest first, caller-bounded page (replaces listOperations as the
     * ChatPanel waiting-link recovery source).
     */
    List<ChatRun> findBySessionIdOrderByCreatedAtDescIdDesc(String sessionId, Pageable pageable);

    /** PLAN-0407 T3.1 Tier-1 status query：会话最新 run（createdAt 降序，id 兜底定序）。 */
    Optional<ChatRun> findFirstBySessionIdOrderByCreatedAtDescIdDesc(String sessionId);

    /**
     * PLAN-0630 M2 (T2.9): the duplicate-hop guard — a chain parent run that already woke this
     * participant has exactly one child run carrying the (parent_run_id, responder) pair. The walk
     * runs inside the parent run row lock, so the second concurrent hop sees the first commit.
     */
    boolean existsByParentRunIdAndAgentPrincipalId(String parentRunId, UUID agentPrincipalId);

    /** PLAN-0507: monitor activity block — non-terminal runs (terminal complement), newest first. */
    List<ChatRun> findBySessionIdAndStatusNotInOrderByCreatedAtDescIdDesc(
            String sessionId, Collection<String> statuses);

    /** PLAN-0507: monitor history window — newest terminal runs (terminalAt desc, id tiebreak). */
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

    /**
     * task-161 / D-1786 面 B：park 一个恢复被延 defer 的 run。{@code 'queued'} 是既有词汇
     * （UI 事实标记 + 对账/取消语义都走它）；lease 一并续期，周期对账不会把合法 parked run
     * 扫成 ambiguous。队列成员资格本身是内存态（{@code RunDispatchQueue}）——本写只落 durable 事实。
     */
    @Modifying
    @Transactional
    @Query("update ChatRun r set r.status = 'queued', r.leaseOwner = :owner, "
            + "r.leaseExpiresAt = :expiresAt, r.updatedAt = CURRENT_INSTANT "
            + "where r.id = :id and r.status in :expectedStatuses")
    int parkRun(@Param("id") UUID id,
                @Param("expectedStatuses") Collection<String> expectedStatuses,
                @Param("owner") String owner,
                @Param("expiresAt") Instant expiresAt);

    /** task-161：排水恢复 —— queued → running，CAS 钉住 parked 状态并换发 lease。 */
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

    /**
     * PLAN-0407 T2.5b：Session-first 路径中的第二把锁。调用方须先锁 parent
     * Session；Run 锁持有到事务提交/回滚，spawn 准入与 cancellation CAS 共用此行。
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select r from ChatRun r where r.id = :id")
    Optional<ChatRun> findByIdForUpdate(@Param("id") UUID id);

    @Query("select r.status from ChatRun r where r.id = :id")
    Optional<String> findStatusById(@Param("id") UUID id);

    /**
     * PLAN-0407 T2.5b：Session→Run 锁持有后执行 cancel 侧 CAS。只从
     * {@link #ACTIVE_LEASE_STATUSES}（在途且未被认领）转为 cancelling，已 cancelling/已终态返回 0
     * 且不覆盖任何状态；updated_at 显式刷新（JPQL 绕过 @PreUpdate）。
     */
    @Modifying
    @Transactional
    @Query("update ChatRun r set r.status = 'cancelling', r.updatedAt = CURRENT_INSTANT "
            + "where r.id = :id and r.status in :expectedStatuses")
    int markCancelling(
            @Param("id") UUID id,
            @Param("expectedStatuses") Collection<String> expectedStatuses);

    // PLAN-0510 A类修复：continuation dispatch 由 ContinuationRunDispatchRequestedEvent 的
    // afterCommit 监听器触发（与 PLAN-0442 的 releaseRun 同形），外层事务已完成但
    // synchronization 标志仍在，REQUIRED 会“加入”已完成事务并报 no transaction is in
    // progress，导致续跑永远起不来。REQUIRES_NEW 挂起完成态资源并开启独立短事务，
    // 普通调用路径行为不变（与下方 releaseLease 同一处置）。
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

    // PLAN-0442 A类修复：releaseRun 常在 afterCommit 事件回调中执行，此时外层
    // 事务已完成但 synchronization/actual-transaction 标志仍在，REQUIRED 会“加入”
    // 已完成事务导致 Hibernate 报 no transaction is in progress（lease 永远释放不掉、
    // 连带 single-flight 与 queue wake 中断）。REQUIRES_NEW 会挂起完成态资源并开启
    // 独立短事务，普通调用路径行为不变。
    @Modifying
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    @Query("update ChatRun r set r.leaseOwner = null, r.leaseExpiresAt = null "
            + "where r.id = :runId and r.leaseOwner = :owner")
    int releaseLease(
            @Param("runId") UUID runId,
            @Param("owner") String owner);

    @Query("select r from ChatRun r where r.status in :activeStatuses")
    List<ChatRun> findRecoverableRuns(@Param("activeStatuses") Collection<String> activeStatuses);

    /** PLAN-0317 T2.6：重启时收敛被取消请求卡住的 run（cancelling 无 lease、不在恢复集内）。 */
    List<ChatRun> findByStatus(String status);

    /**
     * PLAN-0317 T2.7（决策 #9）：周期对账候选——非终态、无有效 lease、且创建已超过
     * 宽限期的 run。调用方必须再用"本进程是否正在处理该 run"做二次保护（避免误伤）。
     */
    @Query("select r from ChatRun r where r.status in :statuses "
            + "and (r.leaseOwner is null or r.leaseExpiresAt is null or r.leaseExpiresAt < :staleBefore) "
            + "and r.createdAt < :createdBefore")
    List<ChatRun> findStaleActiveRuns(@Param("statuses") Collection<String> statuses,
            @Param("staleBefore") Instant staleBefore,
            @Param("createdBefore") Instant createdBefore);

    /**
     * PLAN-0338 切片模型启动补偿：已终态但**主根**没有 captured 投影行的 run
     * （进程在终态捕获前退出、升级前从未写过行，或多根 workspace 里主根失败而副根成功）。
     *
     * <p>task-591：谓词与 {@code RunCheckpointService.capturedRoots(...)} 必须表达同一件事 ——
     * 「这一行是不是主根的 captured 行」：{@code root_id} 为空/空白的老行等价于主根（同一处的
     * {@code isBlank(rootId) ? workspaceId : rootId}），且 captured 含 {@code abnormal-captured}。
     * 用「任一行存在即排除」会让「主根 degraded + 副根 captured」的 run 永远不再被选中，
     * 主根行永久缺失。原生 SQL 是因为 {@code run_checkpoints.source_run_id} 经
     * {@link com.cc01cc.p.xihe.cp.persistence.entity.UuidStringConverter} 映射为字符串，JPQL 无法与
     * {@code chat_runs.id}（UUID）直接比较。调用方按页取用，保证单次启动的补偿量有界。
     */
    @Query(value = "select r.* from chat_runs r where r.status in (:statuses) "
            + "and not exists (select 1 from run_checkpoints c "
            + "where c.source_run_id = r.id "
            + "and coalesce(nullif(c.root_id, ''), r.workspace_id::text) = r.workspace_id::text "
            + "and c.state in ('captured', 'abnormal-captured'))",
            nativeQuery = true)
    List<ChatRun> findTerminalRunsWithoutPrimaryCheckpoint(@Param("statuses") Collection<String> statuses,
            Pageable pageable);
}
