package com.cc01cc.p.xihe.cp.audit;

import com.cc01cc.p.xihe.cp.auth.AgentRunTokenAuthentication;
import com.cc01cc.p.xihe.cp.auth.RunTokenContext;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.PolicyChecked;
import com.cc01cc.p.xihe.cp.config.ProblemDetailsHandler;
import com.cc01cc.p.xihe.cp.entity.ChatRun;
import com.cc01cc.p.xihe.cp.repository.ChatRunRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * task-2235: the Agent-side tool bridge reports its own search/call/refuse facts into the
 * existing operation record. The target tool execution still writes the ordinary
 * {@code mcp_invocation} row; this controller deliberately does not duplicate that success.
 *
 * <p>The caller is a per-run credential. The run in the path is the actor: session, workspace and
 * owner are read off the {@code chat_runs} row, never taken from the request body. An instance-wide
 * service token has no run context and is refused here, so one run cannot write another run's
 * events.</p>
 *
 * <p>The wire accepts summaries only. Query text, schemas, arguments and credentials never enter
 * this surface; {@link AuditLogger#sanitize} is still applied to the stored detail.</p>
 */
@RestController
@RequestMapping("/internal/v1/agent/tool-audit")
public class ToolBridgeAuditController {

    private static final Logger logger = LoggerFactory.getLogger(ToolBridgeAuditController.class);

    private static final String RESOURCE_TYPE = "tool_bridge";
    private static final String ACTION_SEARCH = "tool_bridge_search";
    private static final String ACTION_CALL = "tool_bridge_call";
    private static final String ACTION_REFUSE = "tool_bridge_refuse";

    private final AuditLogger audit;
    private final ChatRunRepository chatRuns;

    public ToolBridgeAuditController(AuditLogger audit, ChatRunRepository chatRuns) {
        this.audit = audit;
        this.chatRuns = chatRuns;
    }

    @PostMapping
    @PolicyChecked(atom = "cap:internal_service")
    public ResponseEntity<?> record(
            Authentication authentication,
            @RequestHeader(value = "X-Chat-Run-Id", required = false) String declaredRunId,
            @RequestHeader(value = "X-Session-Id", required = false) String declaredSessionId,
            @RequestBody(required = false) ToolBridgeEvent body) {
        try {
            RunTokenContext context = AgentRunTokenAuthentication.contextOf(authentication)
                    .orElse(null);
            String runIdText = context != null ? context.runId().toString()
                    : (declaredRunId == null ? "" : declaredRunId.trim());
            if (runIdText.isBlank() || !isUuid(runIdText)) {
                throw new CpApiException(HttpStatus.FORBIDDEN, "RUN_CONTEXT_REQUIRED",
                        "Tool bridge audit requires a run identity");
            }
            if (body == null) {
                throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                        "Tool bridge event is required");
            }
            String event = normalizeEvent(body.event());
            if (event == null) {
                throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                        "event must be tool_search or tool_call");
            }
            String result = normalizeResult(body.result());
            if (result == null) {
                throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                        "result must be ok or rejected");
            }
            UUID runId = UUID.fromString(runIdText);
            ChatRun run = chatRuns.findById(runId)
                    .orElseThrow(() -> new CpApiException(HttpStatus.NOT_FOUND,
                            "RUN_NOT_FOUND", "Chat run not found"));
            if (run.getSessionId() == null || run.getSessionId().isBlank()) {
                throw new CpApiException(HttpStatus.CONFLICT, "RUN_CONTEXT_MISMATCH",
                        "Chat run has no session to attribute");
            }
            if (declaredSessionId != null && !declaredSessionId.isBlank()
                    && !declaredSessionId.trim().equals(run.getSessionId())) {
                throw new CpApiException(HttpStatus.FORBIDDEN, "RUN_CONTEXT_MISMATCH",
                        "Declared session does not belong to this run");
            }
            if (context != null && (!context.runId().equals(runId)
                    || (context.sessionId() != null
                    && !context.sessionId().toString().equals(run.getSessionId())))) {
                throw new CpApiException(HttpStatus.FORBIDDEN, "RUN_CONTEXT_MISMATCH",
                        "Run token does not cover this run");
            }
            String action = event.equals("tool_search") ? ACTION_SEARCH
                    : (result.equals("rejected") ? ACTION_REFUSE : ACTION_CALL);
            String detail = detail(run, runId, body, result);
            UUID auditId = audit.recordDurableChange(run.getUserId(), run.getWorkspaceId(),
                    action, RESOURCE_TYPE, run.getSessionId(), detail);
            Map<String, Object> response = new LinkedHashMap<>();
            response.put("status", "recorded");
            response.put("id", auditId.toString());
            return ResponseEntity.ok(response);
        } catch (CpApiException e) {
            logger.warn("Tool bridge audit rejected: code={}", e.getCode());
            return ProblemDetailsHandler.problemResponse(e.getStatus(), e.getCode(), e.getMessage());
        } catch (IllegalArgumentException e) {
            logger.warn("Tool bridge audit rejected: malformed event");
            return ProblemDetailsHandler.problemResponse(
                    HttpStatus.BAD_REQUEST, "INVALID_REQUEST", e.getMessage());
        }
    }

    static String detail(ChatRun run, UUID runId, ToolBridgeEvent body,
                         String result) {
        String queryHash = safe(body.queryHash(), 64, "queryHash");
        String fingerprint = safe(body.schemaFingerprint(), 64, "schemaFingerprint");
        String toolName = safe(body.toolName(), 128, "toolName");
        String namespace = safe(body.namespace(), 64, "namespace");
        String risk = safe(body.risk(), 16, "risk");
        String reason = safe(body.reason(), 128, "reason");
        StringBuilder detail = new StringBuilder();
        append(detail, "runId", runId.toString());
        append(detail, "sessionId", run.getSessionId());
        append(detail, "workspaceId", run.getWorkspaceId());
        append(detail, "event", normalizeEvent(body.event()));
        append(detail, "result", result);
        if (body.queryLength() != null) {
            detail.append("queryLength=").append(Math.max(0, body.queryLength())).append(';');
        }
        if (queryHash != null) {
            append(detail, "queryHash", queryHash);
        }
        if (body.matchCount() != null) {
            detail.append("matchCount=").append(Math.max(0, body.matchCount())).append(';');
        }
        if (body.candidateCount() != null) {
            detail.append("candidateCount=").append(Math.max(0, body.candidateCount())).append(';');
        }
        if (toolName != null) {
            append(detail, "toolName", toolName);
        }
        if (namespace != null) {
            append(detail, "namespace", namespace);
        }
        if (risk != null) {
            append(detail, "risk", risk);
        }
        if (fingerprint != null) {
            append(detail, "schemaFingerprint", fingerprint);
        }
        if (reason != null) {
            append(detail, "reason", reason);
        }
        return detail.toString();
    }

    private static void append(StringBuilder detail, String key, String value) {
        detail.append(key).append('=').append(AuditLogger.escapeField(value)).append(';');
    }

    private static String normalizeEvent(String value) {
        String clean = value == null ? "" : value.trim().toLowerCase(Locale.ROOT);
        return clean.equals("tool_search") || clean.equals("tool_call") ? clean : null;
    }

    private static boolean isUuid(String value) {
        try {
            UUID.fromString(value);
            return true;
        } catch (IllegalArgumentException invalid) {
            return false;
        }
    }

    private static String normalizeResult(String value) {
        String clean = value == null ? "" : value.trim().toLowerCase(Locale.ROOT);
        return clean.equals("ok") || clean.equals("rejected") ? clean : null;
    }

    /** Keep the audit detail a bounded, separator-safe token; never store user-controlled text. */
    private static String safe(String value, int max, String field) {
        if (value == null || value.isBlank()) {
            return null;
        }
        String trimmed = value.trim();
        if (trimmed.length() > max) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    field + " is longer than " + max + " characters");
        }
        for (int index = 0; index < trimmed.length(); index++) {
            char c = trimmed.charAt(index);
            if (Character.isISOControl(c)) {
                throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                        field + " contains a control character");
            }
        }
        return trimmed;
    }

    /** The Agent's bounded event body; no free-form query or schema is accepted. */
    public record ToolBridgeEvent(
            String event,
            String result,
            String toolName,
            String namespace,
            String risk,
            String schemaFingerprint,
            String queryHash,
            Integer queryLength,
            Integer matchCount,
            Integer candidateCount,
            String reason) {}
}
