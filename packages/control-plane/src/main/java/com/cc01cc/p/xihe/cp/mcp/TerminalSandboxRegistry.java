package com.cc01cc.p.xihe.cp.mcp;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.workspace.WorkspaceTerminalLifecyclePort;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * task-1726 (D-1985): durable CP projection of the Runtime-owned terminal
 * lifecycle.
 *
 * <p>This is deliberately a projection: it never provisions, never authorizes
 * file access and never maps the MXC agent user to an XH member. A pending row
 * is written before the Runtime call, so a crash or transport failure cannot
 * leave an untraceable sandbox. Terminal start and close results update the
 * same row by invocation id.</p>
 */
@Service
public class TerminalSandboxRegistry implements WorkspaceTerminalLifecyclePort {

    private static final Logger logger = LoggerFactory.getLogger(TerminalSandboxRegistry.class);
    private static final Pattern CLOSED_TERMINAL =
            Pattern.compile("closed\\s+(term-[A-Za-z0-9-]+)");
    private static final int REASON_MAX_LENGTH = 64;
    /** Migrations may have not run when a utility/test context still constructs this bean. */
    static boolean schemaUnavailable(Exception failure) {
        Throwable cause = failure;
        while (cause != null) {
            if (cause instanceof java.sql.SQLException sql
                    && "42P01".equals(sql.getSQLState())) {
                return true;
            }
            cause = cause.getCause();
        }
        return false;
    }
    private static final Set<String> RELEASABLE_STATUSES = Set.of(
            TerminalSandbox.STATUS_PENDING,
            TerminalSandbox.STATUS_ACTIVE,
            TerminalSandbox.STATUS_FAILED,
            TerminalSandbox.STATUS_UNKNOWN);
    private static final Set<String> TERMINAL_STATUSES = Set.of(
            TerminalSandbox.STATUS_RELEASED,
            TerminalSandbox.STATUS_ORPHANED);

    private final TerminalSandboxRepository repository;
    private final ObjectMapper objectMapper;

    public TerminalSandboxRegistry(TerminalSandboxRepository repository, ObjectMapper objectMapper) {
        this.repository = repository;
        this.objectMapper = objectMapper;
    }

    public record Registration(UUID id, UUID invocationId, UUID runId) {}

    public record BeginContext(UUID invocationId, String runId, String workspaceId,
                               String userId, String sessionId) {}

    /**
     * Persists the one terminal row for this invocation before CP calls Runtime.
     * A second run or invocation is rejected while the first row exists, even
     * after release; this is the CP-side half of D-1985's one-run limit.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public Registration begin(BeginContext context) {
        UUID invocationId = context == null ? null : context.invocationId();
        UUID runId = context == null ? null : uuid(context.runId());
        UUID workspaceId = context == null ? null : uuid(context.workspaceId());
        UUID userId = context == null ? null : uuid(context.userId());
        UUID sessionId = context == null ? null : uuid(context.sessionId());
        if (invocationId == null || runId == null || workspaceId == null || userId == null) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "TERMINAL_CONTEXT_INCOMPLETE",
                    "terminal_start requires an MCP invocation with workspace and run context");
        }
        if (repository.findByInvocationId(invocationId).isPresent()
                || repository.findByRunId(runId).isPresent()) {
            throw new CpApiException(HttpStatus.CONFLICT, "TERMINAL_ALREADY_REGISTERED",
                    "One ChatRun may own at most one terminal sandbox");
        }

        TerminalSandbox row = new TerminalSandbox();
        row.setId(UUID.randomUUID());
        row.setInvocationId(invocationId);
        row.setRunId(runId);
        row.setSessionId(sessionId);
        row.setWorkspaceId(workspaceId);
        row.setUserId(userId);
        row.setStatus(TerminalSandbox.STATUS_PENDING);
        row.setStartedAt(Instant.now());
        try {
            repository.saveAndFlush(row);
        } catch (DataIntegrityViolationException race) {
            throw new CpApiException(HttpStatus.CONFLICT, "TERMINAL_ALREADY_REGISTERED",
                    "One ChatRun may own at most one terminal sandbox", race);
        } catch (org.springframework.dao.InvalidDataAccessResourceUsageException missingSchema) {
            if (schemaUnavailable(missingSchema)) {
                throw new CpApiException(HttpStatus.SERVICE_UNAVAILABLE,
                        "TERMINAL_PROJECTION_UNAVAILABLE",
                        "terminal projection schema is unavailable", missingSchema);
            }
            throw missingSchema;
        }
        logger.info("[LIFECYCLE] service=cp event=terminal_sandbox_pending "
                        + "invocationId={} runId={} workspaceId={}",
                invocationId, runId, workspaceId);
        return new Registration(row.getId(), invocationId, runId);
    }

    /**
     * Activates the pending row only after the Runtime result is parseable. A
     * malformed success is a failed projection, never an implicit active row.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void activate(UUID invocationId, String responseBody) {
        TerminalSandbox row = repository.findByInvocationId(invocationId).orElse(null);
        if (row == null) {
            logger.warn("[LIFECYCLE] service=cp event=terminal_activation_without_pending "
                    + "invocationId={}", invocationId);
            return;
        }
        if (!TerminalSandbox.STATUS_PENDING.equals(row.getStatus())) {
            return;
        }
        JsonNode payload = jsonPayload(responseBody);
        if (payload == null) {
            markFailed(row, "TERMINAL_RESULT_UNPARSEABLE");
            return;
        }
        String terminalId = text(payload, "terminalId");
        String sandboxId = text(payload, "sandboxId");
        String ephemeralWorkspacePath = text(payload, "ephemeralWorkspacePath");
        String resultRunId = text(payload, "runId");
        if (terminalId == null || sandboxId == null
                || ephemeralWorkspacePath == null || resultRunId == null) {
            markFailed(row, "TERMINAL_RESULT_INCOMPLETE");
            return;
        }
        if (!resultRunId.equalsIgnoreCase(row.getRunId().toString())) {
            logger.warn(
                    "[LIFECYCLE] service=cp event=terminal_run_mismatch invocationId={}",
                    invocationId);
            markFailed(row, "TERMINAL_RUN_MISMATCH");
            return;
        }
        Optional<TerminalSandbox> owner = repository.findByTerminalId(terminalId);
        if (owner.isPresent() && !owner.get().getId().equals(row.getId())) {
            markFailed(row, "TERMINAL_ID_COLLISION");
            return;
        }
        row.setTerminalId(terminalId);
        row.setSandboxId(sandboxId);
        row.setEphemeralWorkspacePath(ephemeralWorkspacePath);
        row.setAgentUserName(text(payload, "agentUserName"));
        row.setAgentUserSid(text(payload, "agentUserSid"));
        row.setStatus(TerminalSandbox.STATUS_ACTIVE);
        row.setStatusReason(null);
        row.setFailedAt(null);
        repository.save(row);
        logger.info("[LIFECYCLE] service=cp event=terminal_sandbox_active "
                        + "invocationId={} runId={} terminalId={}",
                invocationId, row.getRunId(), terminalId);
    }

    /**
     * Records a terminal_start failure or an unknown outcome. The first failed /
     * unknown outcome is final for the pending row; later transport retries only
     * observe it and cannot create a second terminal state.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void fail(UUID invocationId, String reason, boolean unknown) {
        TerminalSandbox row = repository.findByInvocationId(invocationId).orElse(null);
        if (row == null) {
            logger.warn("[LIFECYCLE] service=cp event=terminal_failure_without_pending "
                    + "invocationId={} reason={}", invocationId, safeReason(reason));
            return;
        }
        markFailure(row, unknown ? TerminalSandbox.STATUS_UNKNOWN : TerminalSandbox.STATUS_FAILED,
                reason);
    }

    /**
     * `terminal_close` is a separate MCP invocation from `terminal_start`, so
     * the close key is the ChatRun, not the closing invocation id. The response
     * is used only as a consistency check.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void closeByRun(UUID runId, String responseBody) {
        TerminalSandbox row = repository.findByRunId(runId).orElse(null);
        if (row == null || TERMINAL_STATUSES.contains(row.getStatus())) {
            return;
        }
        String responseTerminalId = closedTerminalId(responseBody);
        if (responseTerminalId != null && row.getTerminalId() != null
                && !responseTerminalId.equals(row.getTerminalId())) {
            row.setStatus(TerminalSandbox.STATUS_UNKNOWN);
            row.setStatusReason("TERMINAL_CLOSE_IDENTITY_MISMATCH");
            row.setFailedAt(Instant.now());
            repository.save(row);
            return;
        }
        release(row, "TERMINAL_CLOSE");
    }

    /**
     * A successful Runtime workspace release closes every terminal in that
     * workspace. CP only calls this after the Runtime call succeeded.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public int releaseWorkspace(UUID workspaceId, String reason) {
        if (workspaceId == null) {
            return 0;
        }
        int released = 0;
        for (TerminalSandbox row : repository.findByWorkspaceIdAndStatusIn(
                workspaceId, RELEASABLE_STATUSES)) {
            if (!TERMINAL_STATUSES.contains(row.getStatus())) {
                release(row, reason);
                released++;
            }
        }
        return released;
    }

    /**
     * Logical workspace deletion does not prove the Runtime closed a terminal.
     * Keep the row auditable but explicitly mark it orphaned, never released.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public int orphanWorkspace(UUID workspaceId, String reason) {
        if (workspaceId == null) {
            return 0;
        }
        int orphaned = 0;
        for (TerminalSandbox row : repository.findByWorkspaceIdAndStatusIn(
                workspaceId, RELEASABLE_STATUSES)) {
            if (TERMINAL_STATUSES.contains(row.getStatus())) {
                continue;
            }
            row.setStatus(TerminalSandbox.STATUS_ORPHANED);
            row.setStatusReason(safeReason(reason));
            row.setFailedAt(Instant.now());
            repository.save(row);
            orphaned++;
        }
        return orphaned;
    }

    /**
     * A failed or unconfirmed Runtime call leaves the real sandbox unknown.
     * Never leave such rows looking active/healthy, and never call them released.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public int unknownWorkspace(UUID workspaceId, String reason) {
        if (workspaceId == null) {
            return 0;
        }
        int unknown = 0;
        for (TerminalSandbox row : repository.findByWorkspaceIdAndStatusIn(
                workspaceId, RELEASABLE_STATUSES)) {
            if (TERMINAL_STATUSES.contains(row.getStatus())) {
                continue;
            }
            row.setStatus(TerminalSandbox.STATUS_UNKNOWN);
            row.setStatusReason(safeReason(reason));
            row.setFailedAt(Instant.now());
            repository.save(row);
            unknown++;
        }
        return unknown;
    }

    /**
     * A pending row from a previous CP process cannot be assumed healthy. Mark
     * it unknown at startup; never delete it and never claim Runtime teardown.
     */
    @Transactional
    public void recoverPendingOnStartup() {
        List<TerminalSandbox> pending;
        try {
            pending = repository.findByStatus(TerminalSandbox.STATUS_PENDING);
        } catch (org.springframework.dao.InvalidDataAccessResourceUsageException missingSchema) {
            if (schemaUnavailable(missingSchema)) {
                logger.warn("[LIFECYCLE] service=cp event=terminal_projection_schema_absent");
                return;
            }
            throw missingSchema;
        }
        if (pending.isEmpty()) {
            return;
        }
        Instant now = Instant.now();
        for (TerminalSandbox row : pending) {
            row.setStatus(TerminalSandbox.STATUS_UNKNOWN);
            row.setStatusReason("CP_RESTART_PENDING");
            row.setFailedAt(now);
            repository.save(row);
        }
        logger.warn("[LIFECYCLE] service=cp event=terminal_pending_recovered count={}",
                pending.size());
    }

    private void markFailed(TerminalSandbox row, String reason) {
        markFailure(row, TerminalSandbox.STATUS_FAILED, reason);
    }

    private void markFailure(TerminalSandbox row, String status, String reason) {
        if (!TerminalSandbox.STATUS_PENDING.equals(row.getStatus())) {
            return;
        }
        row.setStatus(status);
        row.setStatusReason(safeReason(reason));
        row.setFailedAt(Instant.now());
        repository.save(row);
        logger.warn("[LIFECYCLE] service=cp event=terminal_sandbox_failure "
                        + "invocationId={} runId={} status={} reason={}",
                row.getInvocationId(), row.getRunId(), status, row.getStatusReason());
    }

    private void release(TerminalSandbox row, String reason) {
        row.setStatus(TerminalSandbox.STATUS_RELEASED);
        row.setReleaseReason(safeReason(reason));
        row.setReleasedAt(Instant.now());
        row.setStatusReason(null);
        repository.save(row);
        logger.info("[LIFECYCLE] service=cp event=terminal_sandbox_released "
                        + "invocationId={} runId={} reason={}",
                row.getInvocationId(), row.getRunId(), row.getReleaseReason());
    }

    /**
     * Accepts both `result.structuredContent` and the older MCP text-content
     * carriage. Returns the first object payload; never a whole response.
     */
    JsonNode jsonPayload(String responseBody) {
        if (responseBody == null || responseBody.isBlank()) {
            return null;
        }
        try {
            JsonNode root = objectMapper.readTree(responseBody);
            JsonNode result = root.path("result");
            if (result.isMissingNode() || result.isNull()) {
                result = root;
            }
            JsonNode structured = result.path("structuredContent");
            if (structured.isObject()) {
                return structured;
            }
            JsonNode content = result.path("content");
            if (content.isArray()) {
                for (JsonNode block : content) {
                    String text = block.path("text").asText("");
                    JsonNode parsed = parseJsonObject(text);
                    if (parsed != null) {
                        return parsed;
                    }
                }
            }
            return result.isObject() ? result : null;
        } catch (Exception error) {
            logger.warn("[LIFECYCLE] service=cp event=terminal_result_parse_failed failureType={}",
                    error.getClass().getSimpleName());
            return null;
        }
    }

    String closedTerminalId(String responseBody) {
        if (responseBody == null || responseBody.isBlank()) {
            return null;
        }
        JsonNode payload = jsonPayload(responseBody);
        if (payload != null) {
            String fromJson = text(payload, "terminalId");
            if (fromJson != null) {
                return fromJson;
            }
        }
        Matcher matcher = CLOSED_TERMINAL.matcher(responseBody);
        return matcher.find() ? matcher.group(1) : null;
    }

    private JsonNode parseJsonObject(String text) {
        if (text == null || text.isBlank()) {
            return null;
        }
        try {
            JsonNode parsed = objectMapper.readTree(text);
            return parsed.isObject() ? parsed : null;
        } catch (Exception ignored) {
            return null;
        }
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.path(field);
        return value.isTextual() && !value.asText().isBlank() ? value.asText() : null;
    }

    private static String safeReason(String reason) {
        if (reason == null || reason.isBlank()) {
            return "UNSPECIFIED";
        }
        return reason.length() <= REASON_MAX_LENGTH
                ? reason : reason.substring(0, REASON_MAX_LENGTH);
    }

    private static UUID uuid(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return UUID.fromString(value);
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }
}
