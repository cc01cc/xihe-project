package com.cc01cc.p.xihe.cp.chat.service;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.PolicyChecked;
import com.cc01cc.p.xihe.cp.config.ProblemDetailsHandler;
import com.cc01cc.p.xihe.cp.config.TenantContext;
import tools.jackson.databind.JsonNode;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * task-2207: the Session grant face.
 *
 * <p>One read and one full-replacement write. The write carries the same digest-style precondition
 * as the Session config face ({@code If-Match} / {@code body.revision}), and the same authorization
 * component ({@code SessionConfigWriteGuard}) — no second rule, no second write path.</p>
 */
@RestController
@RequestMapping("/api/v1/sessions/{sessionId}/grant")
public class SessionGrantController {

    private final SessionGrantService grants;

    public SessionGrantController(SessionGrantService grants) {
        this.grants = grants;
    }

    @PreAuthorize("isAuthenticated()")
    @PolicyChecked(atom = "action:read")
    @GetMapping
    public ResponseEntity<?> read(@PathVariable String sessionId) {
        String userId = TenantContext.getUserId();
        String workspaceId = TenantContext.getWorkspaceId();
        if (userId == null || userId.isBlank()) {
            return ProblemDetailsHandler.workspaceContextRequired();
        }
        try {
            return ResponseEntity.ok(grants.read(sessionId, userId, workspaceId));
        } catch (CpApiException e) {
            return problem(e);
        }
    }

    @PreAuthorize("isAuthenticated()")
    @PolicyChecked(atom = "action:MANAGE_SESSION_CONFIG")
    @PutMapping
    public ResponseEntity<?> write(@PathVariable String sessionId,
                                   @RequestHeader(value = "If-Match", required = false) String ifMatch,
                                   @RequestBody(required = false) JsonNode body) {
        String userId = TenantContext.getUserId();
        String workspaceId = TenantContext.getWorkspaceId();
        if (userId == null || userId.isBlank()) {
            return ProblemDetailsHandler.workspaceContextRequired();
        }
        try {
            SessionGrantService.Selection selection = selection(body);
            String revision = ifMatch;
            if ((revision == null || revision.isBlank()) && body != null
                    && body.hasNonNull("revision")) {
                revision = body.get("revision").asText();
            }
            return ResponseEntity.ok(grants.write(sessionId, userId, workspaceId, selection, revision));
        } catch (CpApiException e) {
            return problem(e);
        }
    }

    /**
     * Full replacement: every key must be present and be an array or null. An absent key is a
     * malformed request, not "keep the old value" — that ambiguity is exactly how a second write
     * path starts.
     */
    private static SessionGrantService.Selection selection(JsonNode body) {
        if (body == null || !body.isObject()) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "The body must be an object with mcpServers/toolNames/skillIds/credentialIds");
        }
        for (String key : List.of("mcpServers", "toolNames", "skillIds", "credentialIds")) {
            if (!body.has(key)) {
                throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                        key + " is required (send null to inherit, [] for none)");
            }
        }
        return new SessionGrantService.Selection(
                strings(body.get("mcpServers"), "mcpServers"),
                strings(body.get("toolNames"), "toolNames"),
                uuids(body.get("skillIds"), "skillIds"),
                uuids(body.get("credentialIds"), "credentialIds"));
    }

    private static List<String> strings(JsonNode node, String field) {
        if (node == null || node.isNull()) {
            return null;
        }
        if (!node.isArray()) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    field + " must be an array or null");
        }
        List<String> values = new ArrayList<>();
        for (JsonNode entry : node) {
            if (!entry.isTextual() || entry.asText().isBlank()) {
                throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                        field + " entries must be non-blank strings");
            }
            values.add(entry.asText().trim());
        }
        return List.copyOf(values);
    }

    private static List<UUID> uuids(JsonNode node, String field) {
        if (node == null || node.isNull()) {
            return null;
        }
        if (!node.isArray()) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    field + " must be an array or null");
        }
        List<UUID> values = new ArrayList<>();
        for (JsonNode entry : node) {
            try {
                values.add(UUID.fromString(entry.asText("")));
            } catch (IllegalArgumentException malformed) {
                throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                        field + " entries must be uuids");
            }
        }
        return List.copyOf(values);
    }

    private static ResponseEntity<Map<String, Object>> problem(CpApiException e) {
        return ProblemDetailsHandler.problemResponse(e.getStatus(), e.getCode(), e.getMessage());
    }
}
