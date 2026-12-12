package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.auth.entity.UserQuestion;
import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
import com.cc01cc.p.xihe.cp.chat.repository.SessionRepository;
import com.cc01cc.p.xihe.cp.chat.service.SessionReadAccess;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;

/** Extracted helpers. */
final class UserQuestionServiceSupport {
    private static final Logger logger = LoggerFactory.getLogger(UserQuestionService.class);
    private final UserQuestionService owner;
    private final SessionRepository sessions;
    private final SessionReadAccess sessionReadAccess;

    UserQuestionServiceSupport(UserQuestionService owner, SessionRepository sessions,
                               SessionReadAccess sessionReadAccess) {
        this.owner = owner;
        this.sessions = sessions;
        this.sessionReadAccess = sessionReadAccess;
    }
    boolean isSessionVisible(UserQuestion row, String userId) {
        if (userId == null || userId.isBlank() || row.getSessionId() == null) {
            return false;
        }
        try {
            var session = sessions.findById(row.getSessionId()).orElse(null);
            if (session == null) {
                return false;
            }
            return sessionReadAccess
                    .resolve(userId, session.getWorkspaceId(), row.getSessionId().toString())
                    .access()
                    .readAllowed();
        } catch (CpApiException notVisible) {
            return false;
        }
    }
    static String requirePrompt(String prompt) {
        String body = prompt == null ? "" : prompt.trim();
        if (body.isEmpty()) {
            throw new CpApiException(HttpStatus.BAD_GATEWAY, "AGENT_EVENT_INVALID",
                    "The question is empty");
        }
        if (body.length() > UserQuestionService.MAX_PROMPT_LENGTH) {
            throw new CpApiException(HttpStatus.BAD_GATEWAY, "AGENT_EVENT_INVALID",
                    "The question exceeds the " + UserQuestionService.MAX_PROMPT_LENGTH + " character limit");
        }
        return body;
    }
    static String requireAnswer(String answer) {
        String body = answer == null ? "" : answer.trim();
        if (body.isEmpty()) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "answer is required");
        }
        if (body.length() > UserQuestionService.MAX_ANSWER_LENGTH) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "answer exceeds the " + UserQuestionService.MAX_ANSWER_LENGTH + " character limit");
        }
        return body;
    }
    static void requireRunOwnership(ChatRun run, String expectedSessionId,
            String expectedRunId, String userId, String workspaceId) {
        if (!userId.equals(run.getUserId()) || !workspaceId.equals(run.getWorkspaceId())
                || !expectedSessionId.equals(run.getSessionId())) {
            throw new CpApiException(HttpStatus.BAD_GATEWAY, "AGENT_EVENT_ID_MISMATCH",
                    "User question ownership does not match the active chat run");
        }
        if (!expectedRunId.equals(run.getId().toString())) {
            throw new CpApiException(HttpStatus.BAD_GATEWAY, "AGENT_EVENT_ID_MISMATCH",
                    "User question run id does not match the active chat run");
        }
    }
    static UUID parseRunId(String runId) {
        try {
            return UUID.fromString(runId);
        } catch (RuntimeException invalid) {
            throw new CpApiException(HttpStatus.BAD_GATEWAY, "AGENT_EVENT_ID_MISMATCH",
                    "The user question event carries an invalid runId", invalid);
        }
    }
    static UUID parseUserId(String userId) {
        try {
            return UUID.fromString(userId);
        } catch (RuntimeException invalid) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "userId is not a uuid", invalid);
        }
    }
    static CpApiException notFound() {
        return new CpApiException(HttpStatus.NOT_FOUND, "QUESTION_NOT_FOUND",
                "User question not found");
    }
    static String auditDetail(UserQuestion row, int answerLength) {
        return "{\"questionId\":\"" + row.getId() + "\",\"sessionId\":\"" + row.getSessionId()
                + "\",\"state\":\"" + UserQuestion.STATE_ANSWERED + "\",\"answerLength\":"
                + answerLength + "}";
    }
    static void logSettled(String targetState, String scope, int count) {
        if (UserQuestion.STATE_CANCELLED.equals(targetState)) {
            UserQuestionService.logger.info("[LIFECYCLE] service=cp event=run_question_cancelled {} count={}", scope, count);
        } else {
            UserQuestionService.logger.info("[LIFECYCLE] service=cp event=run_question_expired {} count={}", scope, count);
        }
    }
}
