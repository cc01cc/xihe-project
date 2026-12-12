package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.auth.entity.UserQuestion;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

public final class UserQuestionViews {
    private UserQuestionViews() {
    }
    public record UserQuestionView(
            UUID id,
            UUID sessionId,
            UUID runId,
            String state,
            String prompt,
            String answer,
            Instant expiresAt,
            Instant createdAt,
            Instant firstDeliveredAt,
            Instant settledAt) {
    }
    public record UserQuestionListResponse(List<UserQuestionView> items, long pendingCount) {
    }
    public static UserQuestionView toView(UserQuestion row) {
        return new UserQuestionView(row.getId(), row.getSessionId(), row.getRunId(), row.getState(),
                row.getPrompt(), row.getAnswer(), row.getExpiresAt(), row.getCreatedAt(),
                row.getFirstDeliveredAt(), row.getSettledAt());
    }
    public static List<UserQuestionView> toViews(List<UserQuestion> rows) {
        return rows.stream().map(UserQuestionViews::toView).toList();
    }
}
