package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.TenantContext;
import com.cc01cc.p.xihe.cp.chat.entity.Message;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.chat.repository.ChatRunRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionFollowUpItemRepository;
import com.cc01cc.p.xihe.cp.chat.service.BranchPathService;
import com.cc01cc.p.xihe.cp.chat.service.SessionParticipantService;
import com.cc01cc.p.xihe.cp.chat.service.SessionService;
import com.cc01cc.p.xihe.cp.event.TriggerRecords;
import tools.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * PLAN-0489 T1.3（contract: PLAN-0486 spec/scheduled-task.md v3.3 §4 session_wakeup）：
 * 定时任务的会话唤醒分派适配——复用既有 chat 域服务，不绕过任何授权门。
 *
 * <p>四语义落点：① target_gone（session 404/归档/外属归并）→ {@link TargetGoneException}；
 * ② busy（在途 Run 或未清空 follow-up 队列，镜像 {@code ChatSubmissionService}
 * 两个 admission 门的只读预检）→ 复用 {@link FollowUpQueueService#enqueue} 既有
 * 公共入队路径顺延，不计 missed；③ 空闲会话（PLAN-0489 决策 #7）→ 经
 * {@link ChatSubmissionService#createScheduled} 落 origin=scheduled 的 ChatRun +
 * user Message 载体，再以 {@link ScheduledRunDispatchRequestedEvent} 同步事件交给
 * {@code ChatController.dispatchScheduledRun} 走 headless lease/registry/execAsync
 * 执行链（与 spawn 分派同构，不经过 POST /api/v1/chat 的 SSE 订阅门）；
 * ④ 其余内部错误原样抛出（CpApiException/RuntimeException）由分派器转
 * missed(dispatch_failed)。</p>
 */
@Service
public class SessionWakeupService {

    private static final Logger logger = LoggerFactory.getLogger(SessionWakeupService.class);

    /** Scheduled wakeups mirror the follow-up idle path: no tool surface unless the run expands it. */
    private static final String SCHEDULED_TOOL_MODE = "none";

    private final SessionService sessionService;
    private final ChatRunRepository chatRunRepository;
    private final SessionFollowUpItemRepository followUpItemRepository;
    private final FollowUpQueueService followUpQueueService;
    private final BranchPathService branchPathService;
    private final ChatSubmissionService chatSubmissionService;
    private final ApplicationEventPublisher eventPublisher;
    private final ObjectMapper objectMapper;
    private final SessionParticipantService sessionParticipantService;
    /** task-2206: the Session grant, not the trigger caller, decides the Run's tool face. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.springframework.beans.factory.ObjectProvider<com.cc01cc.p.xihe.cp.chat.service.SessionGrantService>
            sessionGrantService;

    public SessionWakeupService(SessionService sessionService,
                                ChatRunRepository chatRunRepository,
                                SessionFollowUpItemRepository followUpItemRepository,
                                FollowUpQueueService followUpQueueService,
                                BranchPathService branchPathService,
                                ChatSubmissionService chatSubmissionService,
                                ApplicationEventPublisher eventPublisher,
                                ObjectMapper objectMapper,
                                SessionParticipantService sessionParticipantService) {
        this.sessionService = sessionService;
        this.chatRunRepository = chatRunRepository;
        this.followUpItemRepository = followUpItemRepository;
        this.followUpQueueService = followUpQueueService;
        this.branchPathService = branchPathService;
        this.chatSubmissionService = chatSubmissionService;
        this.eventPublisher = eventPublisher;
        this.objectMapper = objectMapper;
        this.sessionParticipantService = sessionParticipantService;
    }

    /** started = 已创建 ChatRun 载体；deferred = busy 顺延入 follow-up 队列（不计 missed）。 */
    public record WakeupResult(boolean started, UUID runId) {
        public static WakeupResult started(UUID runId) {
            return new WakeupResult(true, runId);
        }

        public static WakeupResult deferred() {
            return new WakeupResult(false, null);
        }
    }

    /** 目标会话消失（硬删除置 NULL 由分派器前置拦截；此处覆盖 404/归档/外属归并）。 */
    public static class TargetGoneException extends RuntimeException {
        public TargetGoneException(String detail, Throwable cause) {
            super(detail, cause);
        }
    }

    public WakeupResult wakeup(String sessionId, String userId, String workspaceId,
                               String prompt, String idempotencyKey) {
        return wakeup(sessionId, userId, workspaceId, prompt, idempotencyKey, null);
    }

    /**
     * task-86 (decision = (a)): a <b>delegation-derived</b> run (a chain hop with a causal parent run,
     * i.e. what dispatch_agent_task creates) must not inherit its tool surface from the dispatching
     * request nor fall through to the ChatRun column default. The caller — WakeDispatchService, the one
     * place that knows both the woken principal and that this is a delegation edge — passes the value
     * resolved from the woken principal's own context_policy. A null here means the run is NOT
     * delegation-derived (schedule/user/mention paths), which keeps today's value on purpose: task-86
     * only moves the derived path, and the mention/cc surfaces are registered as an open item rather
     * than silently widened here.
     */
    public WakeupResult wakeup(String sessionId, String userId, String workspaceId,
                               String prompt, String idempotencyKey, String derivedToolMode) {
        return wakeup(sessionId, userId, workspaceId, prompt, idempotencyKey, derivedToolMode, null);
    }

    /** D-1980: carry the automation causal context onto the newly created run. */
    public WakeupResult wakeup(String sessionId, String userId, String workspaceId,
                               String prompt, String idempotencyKey, String derivedToolMode,
                               TriggerRecords.Origin origin) {
        return wakeup(sessionId, userId, workspaceId, prompt, idempotencyKey, derivedToolMode,
                origin, null);
    }

    /**
     * task-2197: a woken TO target answers as itself. Its model connection is resolved from that
     * principal (then the Session/profile chain) so one target's missing connection cannot block
     * another target.
     */
    private WakeupResult wakeup(String sessionId, String userId, String workspaceId,
                                String prompt, String idempotencyKey, String derivedToolMode,
                                TriggerRecords.Origin origin, UUID responderPrincipalId) {
        Session session;
        try {
            session = sessionService.requireCurrent(sessionId, userId, workspaceId);
        } catch (CpApiException e) {
            if (HttpStatus.NOT_FOUND.equals(e.getStatus())) {
                throw new TargetGoneException("Scheduled session_wakeup target session is gone: " + sessionId, e);
            }
            throw e;
        }

        // PLAN-0645 D45-06: "busy" no longer means "a run is in flight" — a Session may now run
        // up to {@code maxConcurrentRunsPerSession} runs, so a wake starts immediately unless the
        // cap is already full. This is exactly what unblocks PLAN-0630 T5b.4 step 3: before 0645
        // every mention wake of a Session whose root run was still streaming was deferred into the
        // follow-up queue, so the woken agent's run only ever appeared after the root run ended.
        // A full cap (409 CHAT_IN_PROGRESS from the Session-locked admission) keeps the frozen
        // "deferred = 顺延入队, 不计 missed" semantics, and an outstanding queue keeps deferring
        // because normal Chat admission would otherwise reject with FOLLOW_UP_QUEUE_NOT_EMPTY.
        boolean queueOutstanding = followUpItemRepository.countBySessionIdAndStatusIn(
                sessionId, SessionFollowUpItemRepository.OUTSTANDING_STATUSES) > 0;
        if (!queueOutstanding) {
            // BL-283: the cap refusal must come back as a VALUE, never as an exception escaping a
            // transactional boundary — `createScheduled` is REQUIRED, so a thrown 409 would mark the
            // CALLER's transaction rollback-only and the deferred enqueue/audit below would be lost
            // (the caller then commits into UnexpectedRollbackException). `tryCreateScheduled` catches
            // only CHAT_IN_PROGRESS; everything else still throws.
            WakeupResult started = startScheduledRun(session, sessionId, userId, workspaceId, prompt,
                    idempotencyKey, derivedToolMode, origin, responderPrincipalId);
            if (started != null) {
                return started;
            }
            logger.info("[LIFECYCLE] service=cp event=session_wakeup_deferred sessionId={} "
                    + "reason=run_cap_reached", sessionId);
        }

        String branchId = branchPathService.ensureRootBranchId(sessionId);
        // FollowUpQueueService.enqueue 要求调用方租户上下文与传入 userId/workspaceId 一致
        // （requireTenant）；调度线程无 HTTP 上下文，这里以任务行上持久化的创建者身份
        // （user_id/workspace_id，创建时经真实鉴权落库）建立与 TenantContextInterceptor
        // 等价的租户上下文，enqueue 内部仍校验其与 Session 的归属一致性。
        TenantContext.setUserId(userId);
        TenantContext.setWorkspaceId(workspaceId);
        try {
            followUpQueueService.enqueue(sessionId, userId, workspaceId, idempotencyKey,
                    new FollowUpCreateRequest(prompt, List.of(), branchId,
                            null, null, null));
        } catch (CpApiException e) {
            logger.warn("[LIFECYCLE] service=cp event=session_wakeup_follow_up_enqueue_failed "
                    + "sessionId={} code={}", sessionId, e.getCode());
            throw e;
        } finally {
            TenantContext.clear();
        }
        logger.info("[LIFECYCLE] service=cp event=session_wakeup_deferred sessionId={} reason=queue_or_cap",
                sessionId);
        return WakeupResult.deferred();
    }

    /**
     * PLAN-0624 M4 (D24-03/10): wake-triggered run attributed to a participant. Same
     * admission path as the scheduled wakeup; responder attribution and the G-24
     * trigger_source are stamped inside this transaction (the same dirty-checking
     * boundary as PLAN-0623 M1b-1's user-submission responder write).
     *
     * <p>The responder stamped on the run is the answering agent's <b>principal</b> id — the
     * {@code chat_runs.agent_principal_id} column carries an FK to {@code agent_principals}
     * (V92 R1), and the dispatch-side authorization gate has already verified that row.</p>
     *
     * <p>PLAN-0630 M2 (T2.6, design §4): {@code parentRunId} is the durable wake edge — the run
     * whose output woke this one. It is stamped only for {@code trigger_source ∈ {chain, judge}}
     * (chain hops and judge-gated hops have a causal parent); schedule/user wakes pass {@code null}
     * and stay roots, and spawn rows never reach this method (their parent lives on
     * {@code waiting_on_run_id}). The edge lands in the SAME transaction as the run row, so the
     * durable walk can never observe a run without its parent.</p>
     */
    @org.springframework.transaction.annotation.Transactional
    public WakeupResult wakeupAs(String sessionId, String userId, String workspaceId, String prompt,
                                 String idempotencyKey, java.util.UUID asResponderPrincipalId,
                                 String triggerSource, java.util.UUID parentRunId) {
        return wakeupAs(sessionId, userId, workspaceId, prompt, idempotencyKey, asResponderPrincipalId,
                triggerSource, parentRunId, null);
    }

    /** task-86: see the {@link #wakeup(String, String, String, String, String, String)} overload. */
    public WakeupResult wakeupAs(String sessionId, String userId, String workspaceId, String prompt,
                                 String idempotencyKey, java.util.UUID asResponderPrincipalId,
                                 String triggerSource, java.util.UUID parentRunId,
                                 String derivedToolMode) {
        return wakeupAs(sessionId, userId, workspaceId, prompt, idempotencyKey,
                asResponderPrincipalId, triggerSource, parentRunId, derivedToolMode, null);
    }

    public WakeupResult wakeupAs(String sessionId, String userId, String workspaceId, String prompt,
                                 String idempotencyKey, java.util.UUID asResponderPrincipalId,
                                 String triggerSource, java.util.UUID parentRunId,
                                 String derivedToolMode, TriggerRecords.Origin origin) {
        WakeupResult result = wakeup(sessionId, userId, workspaceId, prompt, idempotencyKey,
                derivedToolMode, origin, asResponderPrincipalId);
        if (result.started() && asResponderPrincipalId != null) {
            chatRunRepository.findById(result.runId()).ifPresent(run -> {
                if (triggerSource != null && !triggerSource.isBlank()) {
                    run.setTriggerSource(triggerSource);
                }
                if (parentRunId != null
                        && ("chain".equals(triggerSource) || "judge".equals(triggerSource))) {
                    run.setParentRunId(parentRunId.toString());
                }
                chatRunRepository.save(run);
            });
        }
        return result;
    }

    /**
     * PLAN-0489 决策 #7: idle path — persist the scheduled ChatRun carrier through
     * the existing submission state machine, then hand off to the headless
     * dispatch chain via the same synchronous event pattern as spawn Runs
     * (no ChatController injection → no dependency cycle).
     */
    private WakeupResult startScheduledRun(Session session, String sessionId, String userId,
                                           String workspaceId, String prompt, String idempotencyKey,
                                           String derivedToolMode, TriggerRecords.Origin origin,
                                           UUID responderPrincipalId) {
        String branchId = branchPathService.ensureRootBranchId(sessionId);
        // task-2197: a TO target resolves its own connection (Agent default → Session/profile),
        // independently of the other targets. A scheduled wake with no target keeps the existing
        // Session-first behaviour.
        String provider = session.getProviderConnectionId() == null ? null : session.getModelProvider();
        String model = session.getProviderConnectionId() == null ? null : session.getModelName();
        String connectionId = session.getProviderConnectionId();
        Long connectionRevision = session.getConnectionRevision();
        UUID scheduledPrincipal = responderPrincipalId;
        if (responderPrincipalId != null) {
            ChatModelResolutionService.Resolution resolution =
                    chatSubmissionService.resolveTargetModelOrNull(session,
                            responderPrincipalId.toString());
            if (resolution == null) {
                throw new CpApiException(HttpStatus.CONFLICT, "LLM_NOT_CONFIGURED",
                        "No model resolved for TO target " + responderPrincipalId
                                + ": set that Agent's default model or an effective model-config profile");
            }
            provider = resolution.provider();
            model = resolution.model();
            connectionId = resolution.providerConnectionId();
            connectionRevision = resolution.connectionRevision();
        } else {
            scheduledPrincipal = sessionParticipantService.responderPrincipalIdFor(
                    UUID.fromString(sessionId), null);
        }
        String principalId = scheduledPrincipal == null ? null : scheduledPrincipal.toString();
        String responderParticipantId = scheduledPrincipal == null ? null
                : sessionParticipantService.participantIdForPrincipal(
                        UUID.fromString(sessionId), scheduledPrincipal)
                .map(UUID::toString)
                .orElseThrow(() -> new CpApiException(HttpStatus.CONFLICT, "PARTICIPANT_NOT_FOUND",
                        "The scheduled Run target is not a participant of its Session"));
        // task-2206: the Session grant is the final grant layer. `derivedToolMode` stays only as
        // the test-only fallback when the grant service is absent (unit contexts).
        var grants = sessionGrantService == null ? null : sessionGrantService.getIfAvailable();
        String toolMode = grants == null
                ? (derivedToolMode == null ? SCHEDULED_TOOL_MODE : derivedToolMode)
                : grants.effectiveToolMode(
                        sessionId, userId, session.getWorkspaceId(), scheduledPrincipal).mode();
        String runId = UUID.randomUUID().toString();
        String requestHash = ChatRequestHash.calculate(objectMapper, prompt, provider, model,
                toolMode, List.of(), Map.of(), principalId, branchId);
        // BL-283: a full run cap answers as an empty Optional instead of a thrown 409 — the throw used
        // to cross `createScheduled`'s REQUIRED boundary and poison the caller's transaction.
        java.util.Optional<ChatSubmissionService.Submission> created = origin == null
                ? chatSubmissionService.tryCreateScheduled(
                        runId, sessionId, userId, workspaceId, branchId, idempotencyKey,
                        requestHash, provider, model, toolMode,
                        connectionId, connectionRevision, null,
                        UUID.randomUUID().toString(), prompt, "[]", List.of(),
                        responderParticipantId,
                        Message.VISIBILITY_INTERNAL)
                : chatSubmissionService.tryCreateScheduled(
                        runId, sessionId, userId, workspaceId, branchId, idempotencyKey,
                        requestHash, provider, model, toolMode,
                        connectionId, connectionRevision, null,
                        UUID.randomUUID().toString(), prompt, "[]", List.of(),
                        responderParticipantId,
                        Message.VISIBILITY_INTERNAL, origin.toJson());
        if (created.isEmpty()) {
            // Deferred by the admission gate: the caller falls through to the follow-up queue and
            // audits outcome=deferred — no Run row was written.
            return null;
        }
        try {
            eventPublisher.publishEvent(new ScheduledRunDispatchRequestedEvent(sessionId,
                    created.get().run().getId().toString()));
        } catch (RuntimeException e) {
            // 与 spawn 分派（AgentSpawnExecutionService.execute）同语义：发布失败只留痕，
            // 已提交的 accepted Run 由后续 reconciliation/终态路径收口。
            logger.error("[LIFECYCLE] service=cp event=session_wakeup_dispatch_failed sessionId={} "
                    + "runId={} failureType={}", sessionId, created.get().run().getId(),
                    e.getClass().getSimpleName(), e);
        }
        logger.info("[LIFECYCLE] service=cp event=session_wakeup_started sessionId={} runId={}",
                sessionId, created.get().run().getId());
        return WakeupResult.started(created.get().run().getId());
    }
}
