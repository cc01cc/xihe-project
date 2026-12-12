package com.cc01cc.p.xihe.cp.policy;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.ProblemDetailsHandler;
import com.cc01cc.p.xihe.cp.config.TenantContext;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.chat.service.SessionService;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/authorization")
public class AuthorizationExplainController {
    private final RequesterAuthority requesterAuthority;
    private final SessionService sessionService;
    public AuthorizationExplainController(RequesterAuthority requesterAuthority,
                                          SessionService sessionService) {
        this.requesterAuthority = requesterAuthority;
        this.sessionService = sessionService;
    }
    @PreAuthorize("isAuthenticated()")
    @PostMapping("/explain")
    public ResponseEntity<?> explain(@RequestBody Map<String, Object> body) {
        try {
            String userId = TenantContext.getUserId();
            if (userId == null) {
                throw ProblemDetailsHandler.missingPrincipalException("No authenticated principal");
            }
            String actionClass = requireText(body, "actionClass");
            String resource = optionalText(body, "resource");
            String sessionId = optionalText(body, "sessionId");
            String workspaceId = TenantContext.getWorkspaceId();
            if (sessionId != null) {
                Session session = sessionService.requireReadable(sessionId, userId, workspaceId);
                workspaceId = session.getWorkspaceId();
            }
            PolicyRequest request = new PolicyRequest(
                    "authorization.explain",
                    List.of(actionClass),
                    List.of(resource == null ? "*" : resource),
                    ToolShape.OPAQUE,
                    userId,
                    workspaceId,
                    sessionId, null, null);
            UUID scopedWorkspaceId = workspaceId == null ? null : UUID.fromString(workspaceId);
            GrantIntersectionEvaluator.GrantExplanation explanation =
                    requesterAuthority.explainForUser(request, scopedWorkspaceId);
            return ResponseEntity.ok(render(explanation));
        } catch (CpApiException e) {
            return problem(e);
        } catch (IllegalArgumentException e) {
            return ProblemDetailsHandler.problemResponse(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    e.getMessage());
        }
    }
    private static Map<String, Object> render(GrantIntersectionEvaluator.GrantExplanation explanation) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("allowed", explanation.allowed());
        body.put("deepestMissingLevel", explanation.deepestMissingLevel());
        body.put("missingAtom", miss(explanation.missingAtom()));
        List<Map<String, Object>> missingLevels = new ArrayList<>(explanation.missingLevels().size());
        for (GrantIntersectionEvaluator.MissingLevel miss : explanation.missingLevels()) {
            missingLevels.add(miss(miss));
        }
        body.put("missingLevels", missingLevels);
        List<Map<String, Object>> matchedGrantRefs = new ArrayList<>(explanation.matchedGrantRefs().size());
        for (GrantIntersectionEvaluator.MatchedGrant match : explanation.matchedGrantRefs()) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("level", match.level());
            row.put("levelLabel", match.levelLabel());
            row.put("actionClass", match.actionClass());
            row.put("resource", match.resource());
            row.put("grantId", match.grantId());
            row.put("grantSource", match.grantSource());
            row.put("originPresetId", match.originPresetId());
            matchedGrantRefs.add(row);
        }
        body.put("matchedGrantRefs", matchedGrantRefs);
        List<Map<String, Object>> evaluatedLevels = new ArrayList<>(explanation.evaluatedLevels().size());
        for (GrantIntersectionEvaluator.EvaluatedLevel level : explanation.evaluatedLevels()) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("level", level.level());
            row.put("label", level.label());
            row.put("atomCount", level.atomCount());
            row.put("matched", level.matched());
            evaluatedLevels.add(row);
        }
        body.put("evaluatedLevels", evaluatedLevels);
        return body;
    }
    private static Map<String, Object> miss(GrantIntersectionEvaluator.MissingLevel miss) {
        if (miss == null) {
            return null;
        }
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("level", miss.level());
        row.put("levelLabel", miss.levelLabel());
        row.put("actionClass", miss.actionClass());
        row.put("resource", miss.resource());
        row.put("reason", miss.reason());
        return row;
    }
    private static String requireText(Map<String, Object> body, String key) {
        String value = optionalText(body, key);
        if (value == null) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", key + " is required");
        }
        return value;
    }
    private static String optionalText(Map<String, Object> body, String key) {
        Object value = body == null ? null : body.get(key);
        if (value == null) {
            return null;
        }
        if (!(value instanceof String text)) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", key + " must be a string");
        }
        return text.isBlank() ? null : text.trim();
    }
    private static ResponseEntity<?> problem(CpApiException e) {
        return ProblemDetailsHandler.problemResponse(e.getStatus(), e.getCode(), e.getMessage());
    }
}
