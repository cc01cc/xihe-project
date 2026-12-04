package com.cc01cc.p.xihe.cp.chat.intersession;

import com.cc01cc.p.xihe.cp.auth.AgentRunTokenAuthentication;
import com.cc01cc.p.xihe.cp.auth.RunTokenContext;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * task-1880: the Agent-facing inter-session message wire.
 *
 * <p>The run in the path is the actor. A run-scoped token must not be able to name a different
 * run; an instance-wide service token remains accepted because this is the existing CP↔Agent
 * trust domain. The target is always a Session id in the body/read path, and the service
 * enforces same workspace, same owner and same root session tree.</p>
 *
 * <p>{@code context_eligible} is false for every row. A separate explicit inject call records the
 * consuming run; merely listing rows never mutates the message.</p>
 */
@RestController
@RequestMapping("/internal/v1/chat/runs/{runId}/inter-session-messages")
public class InterSessionMessageInternalController {

    private final InterSessionMessageService service;

    public InterSessionMessageInternalController(InterSessionMessageService service) {
        this.service = service;
    }

    public record SendRequest(String targetSessionId, String body) {
    }

    @PreAuthorize("hasAuthority('cap:internal_service')")
    @PostMapping
    public ResponseEntity<?> send(@PathVariable String runId,
                                  @RequestBody(required = false) SendRequest request) {
        requireRunScope(runId);
        if (request == null) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "targetSessionId and body are required");
        }
        InterSessionMessageService.MessageRow row = service.sendFromRun(runId,
                request.targetSessionId(), request.body());
        return ResponseEntity.status(HttpStatus.CREATED).body(view(row));
    }

    @PreAuthorize("hasAuthority('cap:internal_service')")
    @GetMapping
    public ResponseEntity<?> list(@PathVariable String runId,
                                  @RequestParam(value = "limit", required = false) Integer limit) {
        requireRunScope(runId);
        List<Map<String, Object>> items = service.listForRun(runId, limit == null ? 20 : limit)
                .stream().map(InterSessionMessageInternalController::view).toList();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("runId", runId);
        body.put("items", items);
        return ResponseEntity.ok(body);
    }

    @PreAuthorize("hasAuthority('cap:internal_service')")
    @PostMapping("/{messageId}/inject")
    public ResponseEntity<?> inject(@PathVariable String runId, @PathVariable String messageId) {
        requireRunScope(runId);
        boolean injected = service.markInjectedForRun(runId, messageId);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("runId", runId);
        body.put("messageId", messageId);
        body.put("injected", injected);
        return ResponseEntity.ok(body);
    }

    private static Map<String, Object> view(InterSessionMessageService.MessageRow row) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("messageId", row.id().toString());
        body.put("rootSessionId", row.rootSessionId().toString());
        body.put("fromSessionId", row.fromSessionId().toString());
        if (row.fromRunId() != null) {
            body.put("fromRunId", row.fromRunId().toString());
        }
        body.put("toSessionId", row.toSessionId().toString());
        body.put("body", row.body());
        body.put("contextEligible", row.contextEligible());
        body.put("createdAt", row.createdAt().toString());
        if (row.injectedAt() != null) {
            body.put("injectedAt", row.injectedAt().toString());
        }
        if (row.injectedRunId() != null) {
            body.put("injectedRunId", row.injectedRunId().toString());
        }
        return body;
    }

    private static void requireRunScope(String runId) {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        RunTokenContext context = AgentRunTokenAuthentication.contextOf(authentication).orElse(null);
        if (context != null && !context.runId().toString().equals(runId)) {
            throw new CpApiException(HttpStatus.FORBIDDEN, "RUN_CONTEXT_MISMATCH",
                    "The run-scoped credential does not cover this run");
        }
    }
}
