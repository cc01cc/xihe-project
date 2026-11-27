package com.cc01cc.p.xihe.cp.chat.submit;

import com.cc01cc.p.xihe.cp.chat.SessionRunConcurrencyGate;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.DbLockTimeout;
import com.cc01cc.p.xihe.cp.entity.Session;
import com.cc01cc.p.xihe.cp.policy.GrantPrincipalPathResolver;
import com.cc01cc.p.xihe.cp.repository.ChatRunRepository;
import com.cc01cc.p.xihe.cp.repository.SessionRepository;
import com.cc01cc.p.xihe.cp.service.AgentPrincipalService;
import com.cc01cc.p.xihe.cp.service.SessionParticipantService;
import jakarta.persistence.EntityManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.util.UUID;

/**
 * task-1232 (D-1958 split, cp-chat-submission-service): the submission admission primitives, moved
 * verbatim out of {@code ChatSubmissionService}.
 *
 * <p>Why this class first: {@code persist} (the spawn/follow-up/scheduled write path) and
 * {@code preflight} (the refusal gate) both begin by taking this Session's row lock and applying the
 * same four checks. While those two lived in the same 1730-line class a later split of {@code persist}
 * would either duplicate them or call back into the class being emptied; as one owner, both later
 * splits depend on this class instead of on each other.</p>
 *
 * <p>All behaviour is unchanged: same lock order ({@code dbLockTimeout.apply()} before
 * {@code findByIdForUpdate}), same codes, same wording. Only visibility moved — the members that
 * were {@code private static} here are package-private static so the remaining code in
 * {@code com.cc01cc.p.xihe.cp.chat} can keep calling them.</p>
 */
@Component
public final class SubmissionAdmission {

    private static final Logger logger = LoggerFactory.getLogger(SubmissionAdmission.class);

    private final SessionRepository sessionRepository;
    private final ChatRunRepository chatRunRepository;
    private final EntityManager entityManager;
    private final DbLockTimeout dbLockTimeout;
    private final SessionParticipantService sessionParticipantService;
    private final GrantPrincipalPathResolver principalPathResolver;
    private final AgentPrincipalService agentPrincipalService;
    private final SessionRunConcurrencyGate runConcurrencyGate;

    public SubmissionAdmission(SessionRepository sessionRepository,
                               ChatRunRepository chatRunRepository,
                               EntityManager entityManager,
                               DbLockTimeout dbLockTimeout,
                               SessionParticipantService sessionParticipantService,
                               GrantPrincipalPathResolver principalPathResolver,
                               AgentPrincipalService agentPrincipalService,
                               SessionRunConcurrencyGate runConcurrencyGate) {
        this.sessionRepository = sessionRepository;
        this.chatRunRepository = chatRunRepository;
        this.entityManager = entityManager;
        this.dbLockTimeout = dbLockTimeout;
        this.sessionParticipantService = sessionParticipantService;
        this.principalPathResolver = principalPathResolver;
        this.agentPrincipalService = agentPrincipalService;
        this.runConcurrencyGate = runConcurrencyGate;
    }

    /**
     * Takes this Session's row lock and applies the identity/ownership/archive/principal checks.
     * Callers MUST hold the returned row's lock for the rest of their transaction.
     */
    public Session bindOrValidateAgentSession(String sessionId, String userId, String workspaceId) {
        UUID sessionUuid = UUID.fromString(sessionId);
        dbLockTimeout.apply();
        if (workspaceId == null) {
            // PLAN-0647 D-678/D-686/D-697: a workspace-less (pure-chat) Session.
            // The workspace binding gates below do not apply: there is no workspace to bind to, so
            //   * the ROW's workspace must be NULL (never adopt a workspace Session), and
            //   * the authorization snapshot is EXPECTED to be NULL (D-686: no tool face), which is
            //     explicitly allowed here instead of falling into the "no bound identity" 403;
            //   * no principal/workspace binding is resolved (D-47-04: owner-only, no workspace path).
            // The run row keeps workspace_id = NULL; the PRIMARY participant is the only identity the
            // admission needs (same invariant as the workspace path).
            Session pureChat = sessionRepository.findByIdForUpdate(sessionUuid)
                    .filter(candidate -> userId.equals(candidate.getUserId())
                            && candidate.getWorkspaceId() == null
                            && !candidate.isArchived())
                    .orElseThrow(SubmissionAdmission::agentSessionForbidden);
            entityManager.refresh(pureChat);
            if (pureChat.getDeleteRequestedAt() != null) {
                throw new CpApiException(HttpStatus.CONFLICT, "SESSION_DELETING",
                        "Session is being deleted");
            }
            if (sessionParticipantService.responderFor(sessionUuid, null) == null) {
                throw agentSessionForbidden();
            }
            return pureChat;
        }
        Session session = sessionRepository.findByIdForUpdate(sessionUuid)
                .filter(candidate -> userId.equals(candidate.getUserId())
                        && workspaceId.equals(candidate.getWorkspaceId())
                        && !candidate.isArchived())
                .orElseThrow(SubmissionAdmission::agentSessionForbidden);
        entityManager.refresh(session);
        if (session.getDeleteRequestedAt() != null) {
            throw new CpApiException(HttpStatus.CONFLICT, "SESSION_DELETING",
                    "Session is being deleted");
        }

        // PLAN-0689 A1 (T1.1 / design §3-B): the F6 "bind the principal of a principal-less
        // placeholder on first Chat" path is deleted together with sessions.agent_principal_id (A7).
        // The snapshot column survives (D-54) as the authorization input; a Session still carries no
        // principal, so there is nothing to bind — the run responder comes from session_participants.
        // The sessionUuid local stays (it is still used by the row lock above); no caller can name a
        // run principal any more (A4b/T1.12), so the responder is resolved below, never passed in.

        // PLAN-0689 A7/D-54 (P0-0): the snapshot column survives as the authorization input, so a NULL
        // snapshot means this Session has no bound agent identity — fail closed before resolving it.
        if (session.getAgentPermissionsSnapshot() == null) {
            throw agentSessionForbidden();
        }
        GrantPrincipalPathResolver.AgentPath path;
        try {
            path = principalPathResolver.resolveAgent(userId, workspaceId, sessionId);
        } catch (IllegalArgumentException e) {
            throw agentSessionForbidden();
        }

        try {
            agentPrincipalService.requireActiveWorkspaceBinding(path.principalId().toString(), workspaceId);
        } catch (CpApiException e) {
            // PLAN-0622 V15 (Lead ruling): a disabled principal is a state conflict (409), not a
            // permission problem. Masking it as 403 would tell the caller to ask for access it
            // already has.
            if ("AGENT_PRINCIPAL_DISABLED".equals(e.getCode())) {
                throw e;
            }
            throw agentSessionForbidden();
        }
        return session;
    }

    /**
     * 锁内准入判定（Session 行锁已由 {@link #bindOrValidateAgentSession} 持有）：
     * 在插入 ChatRun 之前复查幂等键与在途 run 计数。幂等键命中时按 CHAT_IN_PROGRESS
     * 拒绝，让重试方下一次在 controller 层拿到 replay，而不是撞唯一约束 500。
     *
     * <p>PLAN-0645 D45-01：原来的"每会话最多一条非终态 run"（单飞）改成
     * "非终态 run 计数 &lt; cap"（{@code SessionRunConcurrencyGate}）。判定仍在
     * Session 行锁内，因此跨请求/跨实例原子，且不需要 DB 约束（SQL 唯一索引无法表达
     * "≤N"）。{@code cap=1} 逐项复现冻结的单飞行为，即回滚开关。</p>
     *
     * <p>PLAN-0442 的"上一 run 仍在释放租约"检查已删除：它补偿的是 cap=1 下
     * "终态→releaseLease"的毫秒窗口；cap≥2 后它只会把并发重新堵回单飞。</p>
     */
    public void rejectConcurrentSubmission(String sessionId, String userId, String idempotencyKey) {
        if (idempotencyKey != null && chatRunRepository
                .findByUserIdAndSessionIdAndIdempotencyKey(userId, sessionId, idempotencyKey).isPresent()) {
            throw new CpApiException(HttpStatus.CONFLICT, "CHAT_IN_PROGRESS",
                    "Idempotency-Key already has a run for this session");
        }
        runConcurrencyGate.requireSlot(sessionId);
    }

    /**
     * PLAN-0750 / G8 (task-155): the submission-time refusal when the Session has no active Agent
     * principal binding for this Workspace. Carries the dedicated {@code AGENT_PRINCIPAL_MISSING}
     * code (reused from the lease-time refusal — same "no principal" semantics) instead of a bare
     * {@code FORBIDDEN}, so the UI can branch to "bind one in Workspace settings" guidance rather
     * than a generic 403. Detail is the submission-time operator-facing wording.
     */
    public static CpApiException agentSessionForbidden() {
        return new CpApiException(HttpStatus.FORBIDDEN, "AGENT_PRINCIPAL_MISSING",
                "An active Agent principal bound to this Workspace is required");
    }
}
