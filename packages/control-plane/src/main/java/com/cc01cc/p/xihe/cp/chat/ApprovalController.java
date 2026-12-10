package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.config.ProblemDetailsHandler;
import com.cc01cc.p.xihe.cp.config.TenantContext;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

@RestController
@RequestMapping("/api/v1/chat/approvals")
public class ApprovalController {

    private final ApprovalService approvalService;

    public ApprovalController(ApprovalService approvalService) {
        this.approvalService = approvalService;
    }

    @PreAuthorize("isAuthenticated()")
    @PostMapping("/{requestId}/decision")
    public ResponseEntity<?> decide(@PathVariable String requestId, @RequestBody Map<String, Object> body) {
        String userId = TenantContext.getUserId();
        String workspaceId = TenantContext.getWorkspaceId();
        if (userId == null || workspaceId == null) {
            return ProblemDetailsHandler.workspaceContextRequired();
        }
        try {
            return ResponseEntity.ok(approvalService.decide(requestId, userId, workspaceId, parseDecision(body)));
        } catch (com.cc01cc.p.xihe.cp.config.CpApiException e) {
            return ProblemDetailsHandler.problemResponse(e.getStatus(), e.getCode(), e.getMessage());
        }
    }

    /** Parses the single structured decision shape. Unknown fields and shapes fail closed. */
    static ApprovalDecision parseDecision(Map<String, Object> body) {
        if (body == null) {
            throw new com.cc01cc.p.xihe.cp.config.CpApiException(
                    HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "decision is required");
        }
        if (body.containsKey("approved")) {
            throw invalid("approved is not supported; use decision");
        }
        Object rawDecision = body.get("decision");
        if (!(rawDecision instanceof String decisionValue)) {
            throw new com.cc01cc.p.xihe.cp.config.CpApiException(
                    HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "decision is required");
        }
        ApprovalDecision.Kind kind = ApprovalDecision.Kind.fromWire(decisionValue);
        String actionClass = null;
        String resource = null;
        if (body.containsKey("rule")) {
            Object rule = body.get("rule");
            if (!(rule instanceof Map<?, ?> ruleMap)) {
                throw invalid("rule must be an object");
            }
            actionClass = ruleText(ruleMap, "actionClass");
            resource = ruleText(ruleMap, "resource");
        }
        return ApprovalDecision.of(kind, asText(body.get("feedback")), asText(body.get("layer")),
                actionClass, resource);
    }

    private static String ruleText(Map<?, ?> rule, String key) {
        if (!rule.containsKey(key)) {
            return null;
        }
        Object value = rule.get(key);
        if (!(value instanceof String text)) {
            throw invalid("rule." + key + " must be a string");
        }
        return text;
    }

    private static com.cc01cc.p.xihe.cp.config.CpApiException invalid(String detail) {
        return new com.cc01cc.p.xihe.cp.config.CpApiException(
                HttpStatus.BAD_REQUEST, "INVALID_REQUEST", detail);
    }

    private static String asText(Object value) {
        return value == null ? null : String.valueOf(value);
    }
}
