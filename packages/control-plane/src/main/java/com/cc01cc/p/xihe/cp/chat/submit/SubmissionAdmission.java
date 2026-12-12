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
    public Session bindOrValidateAgentSession(String sessionId, String userId, String workspaceId) {
        UUID sessionUuid = UUID.fromString(sessionId);
        dbLockTimeout.apply();
        if (workspaceId == null) {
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
        return session;
    }
    public void rejectConcurrentSubmission(String sessionId, String userId, String idempotencyKey) {
        if (idempotencyKey != null && chatRunRepository
                .findByUserIdAndSessionIdAndIdempotencyKey(userId, sessionId, idempotencyKey).isPresent()) {
            throw new CpApiException(HttpStatus.CONFLICT, "CHAT_IN_PROGRESS",
                    "Idempotency-Key already has a run for this session");
        }
        runConcurrencyGate.requireSlot(sessionId);
    }
    public static CpApiException agentSessionForbidden() {
        return new CpApiException(HttpStatus.FORBIDDEN, "AGENT_PRINCIPAL_MISSING",
                "An active Agent principal bound to this Workspace is required");
    }
}
