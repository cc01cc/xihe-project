package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.entity.Session;
import com.cc01cc.p.xihe.cp.repository.SessionRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * task-1880: durable inter-session messages inside one root session tree.
 *
 * <p>One direction, one target Session; the row is never auto-injected into any Agent context.
 * {@code contextEligible} defaults to false and {@link #markInjected} records the run that
 * explicitly pulled it in, which is the only allowed path into a context. Bodies are untrusted
 * text: validation bounds them, logs only carry ids and lengths, and the read face never widens
 * session visibility (callers resolve visibility before calling here).</p>
 *
 * <p>This is deliberately not a second message/session state source: no session is created, no
 * participant row is touched, and a reply is just another directed message.</p>
 */
@Service
public class InterSessionMessageService {

    private static final Logger logger = LoggerFactory.getLogger(InterSessionMessageService.class);

    public static final int MAX_BODY_LENGTH = 8000;
    private static final int DEFAULT_LIST_LIMIT = 20;
    private static final int MAX_LIST_LIMIT = 100;

    private static final RowMapper<MessageRow> ROW_MAPPER = (ResultSet rs, int rowNum) -> map(rs);

    private final JdbcTemplate jdbcTemplate;
    private final SessionRepository sessions;
    private final DelegationBudgetService delegationBudgetService;
    private final AuditLogger auditLogger;

    public InterSessionMessageService(JdbcTemplate jdbcTemplate, SessionRepository sessions,
                                      DelegationBudgetService delegationBudgetService,
                                      AuditLogger auditLogger) {
        this.jdbcTemplate = jdbcTemplate;
        this.sessions = sessions;
        this.delegationBudgetService = delegationBudgetService;
        this.auditLogger = auditLogger;
    }

    /** One durable directed message; {@code injectedAt}/{@code injectedRunId} pair is optional. */
    public record MessageRow(UUID id, UUID workspaceId, UUID rootSessionId, UUID fromSessionId,
                             UUID fromRunId, UUID toSessionId, String body, boolean contextEligible,
                             Instant createdAt, Instant injectedAt, UUID injectedRunId) {
        @Override
        public String toString() {
            return "InterSessionMessage[id=" + id + ", toSessionId=" + toSessionId + "]";
        }
    }

    /**
     * Persists one directed message. Both Sessions must exist, share the workspace and resolve to
     * the supplied root; any mismatch is a 409 so a cross-team write can never silently land.
     */
    @Transactional
    public MessageRow send(String workspaceId, String rootSessionId, String fromSessionId,
                           String fromRunId, String toSessionId, String body) {
        UUID workspaceUuid = requireUuid(workspaceId, "workspaceId");
        UUID rootUuid = requireUuid(rootSessionId, "rootSessionId");
        UUID fromUuid = requireUuid(fromSessionId, "fromSessionId");
        UUID toUuid = requireUuid(toSessionId, "toSessionId");
        UUID fromRunUuid = fromRunId == null ? null : requireUuid(fromRunId, "fromRunId");
        String normalizedBody = requireBody(body);
        if (fromUuid.equals(toUuid)) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "fromSessionId and toSessionId must differ");
        }
        Session from = requireSession(fromUuid, "fromSessionId");
        Session to = requireSession(toUuid, "toSessionId");
        if (!workspaceUuid.toString().equals(from.getWorkspaceId())
                || !workspaceUuid.toString().equals(to.getWorkspaceId())) {
            throw new CpApiException(HttpStatus.CONFLICT, "INTER_SESSION_WORKSPACE_MISMATCH",
                    "Both Sessions must belong to the declared workspace");
        }
        if (!rootUuid.toString().equals(delegationBudgetService.rootSessionIdOf(from))
                || !rootUuid.toString().equals(delegationBudgetService.rootSessionIdOf(to))) {
            throw new CpApiException(HttpStatus.CONFLICT, "INTER_SESSION_OUT_OF_TREE",
                    "Both Sessions must belong to the declared root session tree");
        }
        UUID id = UUID.randomUUID();
        Instant createdAt = Instant.now();
        jdbcTemplate.update("INSERT INTO inter_session_messages "
                        + "(id, workspace_id, root_session_id, from_session_id, from_run_id, "
                        + "to_session_id, body, context_eligible, created_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, false, ?)",
                id, workspaceUuid, rootUuid, fromUuid, fromRunUuid, toUuid, normalizedBody,
                Timestamp.from(createdAt));
        // Body excluded on purpose: only identity and length may leave this layer.
        logger.info("[LIFECYCLE] service=cp event=inter_session_message_sent messageId={} "
                        + "fromSessionId={} toSessionId={} bodyLength={}", id, fromUuid, toUuid,
                normalizedBody.length());
        auditLogger.recordDurableChange(null, workspaceUuid.toString(), "inter_session_message_sent",
                "inter_session_message", id.toString(),
                "{\"messageId\":\"" + id + "\",\"fromSessionId\":\"" + fromUuid
                        + "\",\"toSessionId\":\"" + toUuid + "\",\"length\":"
                        + normalizedBody.length() + "}");
        return new MessageRow(id, workspaceUuid, rootUuid, fromUuid, fromRunUuid, toUuid,
                normalizedBody, false, createdAt, null, null);
    }

    /** Newest-first read face; the caller has already resolved visibility of the target Session. */
    @Transactional(readOnly = true)
    public List<MessageRow> listForTarget(String toSessionId, int limit) {
        UUID toUuid = requireUuid(toSessionId, "toSessionId");
        int size = limit <= 0 ? DEFAULT_LIST_LIMIT : Math.min(limit, MAX_LIST_LIMIT);
        return jdbcTemplate.query("SELECT * FROM inter_session_messages WHERE to_session_id = ? "
                        + "ORDER BY created_at DESC, id DESC LIMIT ?",
                ROW_MAPPER, toUuid, size);
    }

    /**
     * Marks the explicit pull into one run. Idempotent: only a never-injected row moves, so a
     * replay cannot rewrite the audit pair.
     */
    @Transactional
    public boolean markInjected(String messageId, String runId) {
        UUID messageUuid = requireUuid(messageId, "messageId");
        UUID runUuid = requireUuid(runId, "runId");
        int updated = jdbcTemplate.update("UPDATE inter_session_messages SET injected_at = ?, "
                        + "injected_run_id = ? WHERE id = ? AND injected_at IS NULL",
                Timestamp.from(Instant.now()), runUuid, messageUuid);
        if (updated > 0) {
            logger.info("[LIFECYCLE] service=cp event=inter_session_message_injected messageId={} "
                    + "runId={}", messageUuid, runUuid);
        }
        return updated > 0;
    }

    private Session requireSession(UUID sessionId, String field) {
        return sessions.findById(sessionId)
                .orElseThrow(() -> new CpApiException(HttpStatus.NOT_FOUND,
                        "INTER_SESSION_SESSION_NOT_FOUND", field + " does not exist"));
    }

    private static String requireBody(String body) {
        String normalized = body == null ? "" : body.trim();
        if (normalized.isEmpty()) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "body is required");
        }
        if (normalized.length() > MAX_BODY_LENGTH) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "body exceeds the " + MAX_BODY_LENGTH + " character limit");
        }
        return normalized;
    }

    private static UUID requireUuid(String value, String field) {
        if (value == null || value.isBlank()) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", field + " is required");
        }
        try {
            return UUID.fromString(value.trim());
        } catch (IllegalArgumentException invalid) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    field + " is not a uuid");
        }
    }

    private static MessageRow map(ResultSet rs) throws SQLException {
        return new MessageRow(
                rs.getObject("id", UUID.class),
                rs.getObject("workspace_id", UUID.class),
                rs.getObject("root_session_id", UUID.class),
                rs.getObject("from_session_id", UUID.class),
                rs.getObject("from_run_id", UUID.class),
                rs.getObject("to_session_id", UUID.class),
                rs.getString("body"),
                rs.getBoolean("context_eligible"),
                toInstant(rs.getTimestamp("created_at")),
                toInstant(rs.getTimestamp("injected_at")),
                rs.getObject("injected_run_id", UUID.class));
    }

    private static Instant toInstant(Timestamp timestamp) {
        return timestamp == null ? null : timestamp.toInstant();
    }
}
