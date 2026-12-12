package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.TenantContext;
import com.cc01cc.p.xihe.cp.auth.entity.UserQuestion;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import java.util.UUID;

@RestController
public class UserQuestionController {
    private static final int DEFAULT_LIMIT = 20;
    private static final int MAX_LIMIT = 100;
    private final UserQuestionService service;
    public UserQuestionController(UserQuestionService service) {
        this.service = service;
    }
    @PreAuthorize("isAuthenticated()")
    @GetMapping("/api/v1/user-questions")
    public ResponseEntity<?> list(@RequestParam(value = "state", required = false) String state,
                                  @RequestParam(value = "limit", required = false) Integer limit) {
        String userId = caller();
        String effectiveState = (state == null || state.isBlank())
                ? UserQuestion.STATE_PENDING
                : state;
        if (!UserQuestion.STATE_PENDING.equals(effectiveState)) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "state must be pending");
        }
        int size = limitOrDefault(limit);
        UserQuestionService.ProjectionSnapshot snapshot =
                service.findProjectionWithCount(userId, effectiveState, size);
        return ResponseEntity.ok(new UserQuestionViews.UserQuestionListResponse(
                UserQuestionViews.toViews(snapshot.items()), snapshot.pendingCount()));
    }
    @PreAuthorize("isAuthenticated()")
    @GetMapping("/api/v1/user-questions/{id}")
    public ResponseEntity<?> get(@PathVariable("id") String id) {
        String userId = caller();
        return ResponseEntity.ok(UserQuestionViews.toView(service.findReadable(questionId(id), userId)));
    }
    @PreAuthorize("isAuthenticated()")
    @PostMapping("/api/v1/user-questions/{id}/answer")
    public ResponseEntity<?> answer(@PathVariable("id") String id,
                                    @RequestBody(required = false) AnswerRequest body) {
        String userId = caller();
        String answer = body == null ? null : body.answer();
        UserQuestion answered = service.answer(questionId(id), userId, answer);
        return ResponseEntity.ok(UserQuestionViews.toView(answered));
    }
    public record AnswerRequest(String answer) {
    }
    private static String caller() {
        String userId = TenantContext.getUserId();
        if (userId == null || userId.isBlank()) {
            throw new CpApiException(HttpStatus.UNAUTHORIZED, "AUTHORIZATION_REQUIRED",
                    "Authentication required");
        }
        return userId;
    }
    private static int limitOrDefault(Integer limit) {
        if (limit == null) {
            return DEFAULT_LIMIT;
        }
        if (limit < 1) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "limit must be at least 1");
        }
        return Math.min(limit, MAX_LIMIT);
    }
    private static UUID questionId(String rawId) {
        try {
            return UUID.fromString(rawId);
        } catch (RuntimeException malformed) {
            throw new CpApiException(HttpStatus.NOT_FOUND, "QUESTION_NOT_FOUND",
                    "User question not found");
        }
    }
}
