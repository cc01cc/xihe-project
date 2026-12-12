package com.cc01cc.p.xihe.cp.chat.submit;

import com.cc01cc.p.xihe.cp.chat.SessionRunConcurrencyGate;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.DbLockTimeout;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.chat.repository.ChatRunRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionRepository;
import jakarta.persistence.EntityManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.util.UUID;

/**
 * The submission admission primitives.
 *
 * <p>{@code persist} (the spawn/follow-up/scheduled write path) and {@code preflight} (the refusal
 * gate) both begin by taking this Session's row lock and applying the same four checks. This class
 * owns them once, so both paths depend on it instead of on each other.</p>
 *
 * <p>Contract: lock order ({@code dbLockTimeout.apply()} before {@code findByIdForUpdate}), codes
 * and wording. The members are package-private static so the rest of
 * {@code com.cc01cc.p.xihe.cp.chat} can call them.</p>
 */
@Component
public final class SubmissionAdmission {

    private static final Logger logger = LoggerFactory.getLogger(SubmissionAdmission.class);

    private final SessionRepository sessionRepository;
    private final ChatRunRepository chatRunRepository;
    private final EntityManager entityManager;
    private final DbLockTimeout dbLockTimeout;
    private final SessionRunConcurrencyGate runConcurrencyGate;

    public SubmissionAdmission(SessionRepository sessionRepository,
                               ChatRunRepository chatRunRepository,
                               EntityManager entityManager,
                               DbLockTimeout dbLockTimeout,
                               SessionRunConcurrencyGate runConcurrencyGate) {
        this.sessionRepository = sessionRepository;
        this.chatRunRepository = chatRunRepository;
        this.entityManager = entityManager;
        this.dbLockTimeout = dbLockTimeout;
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
            // A workspace-less (pure-chat) Session.
            // The workspace binding gates below do not apply: there is no workspace to bind to, so
            //   * the ROW's workspace must be NULL (never adopt a workspace Session), and
            //   * the authorization snapshot is EXPECTED to be NULL (no tool face), which is
            //     explicitly allowed here instead of falling into the "no bound identity" 403;
            //   * no principal/workspace binding is resolved (owner-only, no workspace path).
            // The run row keeps workspace_id = NULL; the default-TO participant is the only identity the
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
            // 没有 TO 的纯聊会话也是合法会话 —— 「没有成员关系」只意味着解析不出 TO，
            // 不构成发送的拒绝。是否真的派发 run 由提交面按「有没有 responder」决定。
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

        // A Session carries no principal column, so there is nothing to bind on first Chat — the
        // run responder comes from session_participants. The snapshot column is the authorization
        // input. The sessionUuid local stays (it is still used by the row lock above); no caller can
        // name a run principal, so the responder is resolved below, never passed in.

        // 「会话有没有智能体」不是发消息的准入门：snapshot 为 null、主体没有 active 工作区绑定，
        // 都不拦发送。没有 TO 的会话只落消息、不派发 run；有 TO 时由 responder 解析决定谁跑。
        return session;
    }

    /**
     * 锁内准入判定（Session 行锁已由 {@link #bindOrValidateAgentSession} 持有）：
     * 在插入 ChatRun 之前复查幂等键与在途 run 计数。幂等键命中时按 CHAT_IN_PROGRESS
     * 拒绝，让重试方下一次在 controller 层拿到 replay，而不是撞唯一约束 500。
     *
     * <p>准入判定是"非终态 run 计数 &lt; cap"（{@code SessionRunConcurrencyGate}），不是
     * "每会话最多一条非终态 run"（单飞）。判定在 Session 行锁内，因此跨请求/跨实例原子，
     * 且不需要 DB 约束（SQL 唯一索引无法表达 "≤N"）。{@code cap=1} 即单飞行为。</p>
     *
     * <p>不检查"上一 run 仍在释放租约"：cap≥2 时该检查只会把并发堵回单飞。</p>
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
     * The submission-time refusal when the Session has no active Agent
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
