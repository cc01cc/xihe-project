package com.cc01cc.p.xihe.cp.policy;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.ProblemDetailsHandler;
import com.cc01cc.p.xihe.cp.config.TenantContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/v1/sessions/{sessionId}/temporary-grants")
public class SessionTemporaryGrantController {
    private final SessionTemporaryGrantService service;
    private final ObjectMapper objectMapper;
    public SessionTemporaryGrantController(SessionTemporaryGrantService service,
                                           ObjectMapper objectMapper) {
        this.service = service;
        this.objectMapper = objectMapper;
    }
    @PreAuthorize("isAuthenticated()")
    @PostMapping
    public ResponseEntity<?> issue(@PathVariable String sessionId,
                                   @RequestBody(required = false) Map<String, Object> body) {
        String userId = TenantContext.getUserId();
        String workspaceId = TenantContext.getWorkspaceId();
        if (userId == null || userId.isBlank() || workspaceId == null || workspaceId.isBlank()) {
            return problem(CpApiException.workspaceContextRequired());
        }
        SessionTemporaryGrant row;
        try {
            Integer ttl = ttlSeconds(body);
            row = service.issue(userId, workspaceId, sessionId, atomsTree(body), ttl);
        } catch (CpApiException e) {
            return problem(e);
        }
        return ResponseEntity.status(HttpStatus.CREATED).body(view(row));
    }
    @PreAuthorize("isAuthenticated()")
    @GetMapping
    public ResponseEntity<?> list(@PathVariable String sessionId) {
        String userId = TenantContext.getUserId();
        String workspaceId = TenantContext.getWorkspaceId();
        if (userId == null || userId.isBlank()) {
            return problem(CpApiException.workspaceContextRequired());
        }
        List<Map<String, Object>> views = new ArrayList<>();
        try {
            for (SessionTemporaryGrant row : service.list(userId, workspaceId, sessionId)) {
                views.add(view(row));
            }
        } catch (CpApiException e) {
            return problem(e);
        }
        return ResponseEntity.ok(views);
    }
    @PreAuthorize("isAuthenticated()")
    @DeleteMapping("/{grantId}")
    public ResponseEntity<?> revoke(@PathVariable String sessionId, @PathVariable String grantId) {
        String userId = TenantContext.getUserId();
        String workspaceId = TenantContext.getWorkspaceId();
        if (userId == null || userId.isBlank()) {
            return problem(CpApiException.workspaceContextRequired());
        }
        try {
            service.revoke(userId, workspaceId, sessionId, grantId);
        } catch (CpApiException e) {
            return problem(e);
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("grantId", grantId);
        payload.put("revoked", true);
        return ResponseEntity.ok(payload);
    }
    private static Map<String, Object> view(SessionTemporaryGrant row) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("id", row.id());
        payload.put("sessionId", row.sessionId());
        payload.put("principalId", row.principalId());
        payload.put("atoms", SessionTemporaryGrantService.atomViews(row));
        payload.put("grantedBy", row.grantedByUserId());
        payload.put("grantedAt", row.grantedAt() == null ? null : row.grantedAt().toString());
        payload.put("expiresAt", row.expiresAt() == null ? null : row.expiresAt().toString());
        payload.put("revokedAt", row.revokedAt() == null ? null : row.revokedAt().toString());
        return payload;
    }
    private JsonNode atomsTree(Map<String, Object> body) {
        Object atoms = body == null ? null : body.get("atoms");
        return atoms == null ? null : objectMapper.valueToTree(atoms);
    }
    private static Integer ttlSeconds(Map<String, Object> body) {
        Object value = body == null ? null : body.get("ttlSeconds");
        if (value == null) {
            return null;
        }
        if (value instanceof Integer integer) {
            return integer;
        }
        if (value instanceof Long longValue
                && longValue >= Integer.MIN_VALUE && longValue <= Integer.MAX_VALUE) {
            return longValue.intValue();
        }
        throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                "ttlSeconds must be an integer number of seconds");
    }
    private static ResponseEntity<?> problem(CpApiException e) {
        return ProblemDetailsHandler.problemResponse(e.getStatus(), e.getCode(), e.getMessage());
    }
}
