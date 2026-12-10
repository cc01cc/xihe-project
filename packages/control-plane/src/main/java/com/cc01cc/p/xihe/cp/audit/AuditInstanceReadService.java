package com.cc01cc.p.xihe.cp.audit;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * task-2182: read model for the instance operation record.
 *
 * <p>It reads exactly {@code audit_logs} rows explicitly marked with instance scope and
 * {@code config_audit} rows at {@code layer='instance'}, never the four-domain
 * {@code v_audit_entries} view. Workspace foreign-key deletion cannot change an audit row's scope.</p>
 *
 * <p>Authorization is the controller's {@code cap:instance:admin} gate, not a SQL predicate: an
 * instance operation record belongs to the instance, not to an owner row. The service is read-only and does
 * not write any audit row for a refused request, so the refusal cannot reveal existence either.</p>
 *
 * <p><b>Redaction boundary.</b> {@code audit_logs.details} and {@code config_audit.old_value/
 * new_value} are free text and may contain a credential, token or key. The wire projection is a
 * whitelist: only an action/resource/config identity plus a bounded redacted detail survives. The
 * raw columns never enter the response, and config before/after values never do at all.</p>
 */
@Service
public class AuditInstanceReadService {

    private static final String COLUMNS = "entry_type, source, entry_id, action, resource_type, resource_id, "
            + "actor_user_id, on_behalf_of_user_id, workspace_id, details, created_at, environment, "
            + "request_id, layer, domain, config_key";

    /**
     * The operation record is one relation over both sources; the exact filters stay on the view columns.
     * Config rows derive their filterable action/resourceType in the view (V291), so a query need
     * not special-case entry_type.
     */
    private static final String FROM = " FROM v_instance_audit_entries";

    private static final int MAX_DETAIL_CHARS = 400;

    /**
     * Read-side-only credential scrub for older/externally written detail rows. The write-path
     * {@link AuditLogger#sanitize} already redacts bearer tokens and its sensitive assignments;
     * the instance operation record additionally treats a bare {@code credential} or {@code key} assignment
     * as secret material because a hand-written row can contain it.
     */
    private static final Pattern CREDENTIAL_OR_KEY_ASSIGNMENT = Pattern.compile(
            "(?i)(?<![A-Za-z0-9_])(\\\"?)(credential|credentials|token|key|private[_-]?key"
                    + "|signing[_-]?key|encryption[_-]?key)(\\\"?)(\\s*[:=]\\s*)"
                    + "(\\\"(?:\\\\.|[^\\\"])*\\\"|'(?:\\\\.|[^'])*'|\\{[^{}]*\\}"
                    + "|\\[[^\\[\\]]*\\]|[^\\s,;}]+)");

    private final JdbcTemplate jdbcTemplate;

    public AuditInstanceReadService(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    /** One paged result of the instance view; {@code totalPages} is 0 for an empty set. */
    public record AuditInstancePage(List<Map<String, Object>> entries, int page, int size,
                                    long totalElements, int totalPages) {}

    /**
     * Admin-only list. {@code action} / {@code resourceType} are exact filters; {@code from} is
     * inclusive and {@code to} exclusive, matching the style of the existing principal window.
     * Config changes use the derived action {@code config_updated} and resource type {@code config}.
     */
    @Transactional(readOnly = true)
    public AuditInstancePage list(String action, String resourceType, Instant from, Instant to,
                                  int page, int size) {
        if (from != null && to != null && !from.isBefore(to)) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "from must be before to");
        }
        List<String> clauses = new ArrayList<>();
        List<Object> params = new ArrayList<>();
        if (action != null) {
            clauses.add("action = ?");
            params.add(action);
        }
        if (resourceType != null) {
            clauses.add("resource_type = ?");
            params.add(resourceType);
        }
        appendWindow(clauses, params, from, to);
        String where = clauses.isEmpty() ? "" : " WHERE " + String.join(" AND ", clauses);

        RowMapper<AuditInstanceRow> mapper = AuditInstanceReadService::mapRow;
        Long total = jdbcTemplate.queryForObject(
                "SELECT COUNT(*)" + FROM + where, Long.class, params.toArray());
        long totalElements = total == null ? 0L : total;

        List<Object> pageParams = new ArrayList<>(params);
        pageParams.add(size);
        pageParams.add((long) page * size);
        List<AuditInstanceRow> rows = jdbcTemplate.query(
                "SELECT " + COLUMNS + FROM + where
                        + " ORDER BY created_at DESC, entry_id DESC LIMIT ? OFFSET ?",
                mapper, pageParams.toArray());
        List<Map<String, Object>> entries = rows.stream().map(AuditInstanceReadService::toWireEntry)
                .toList();

        int totalPages = totalElements == 0L ? 0
                : (int) Math.ceil((double) totalElements / (double) size);
        return new AuditInstancePage(entries, page, size, totalElements, totalPages);
    }

    private static void appendWindow(List<String> clauses, List<Object> params,
                                     Instant from, Instant to) {
        if (from != null) {
            clauses.add("created_at >= ?");
            params.add(OffsetDateTime.ofInstant(from, ZoneOffset.UTC));
        }
        if (to != null) {
            clauses.add("created_at < ?");
            params.add(OffsetDateTime.ofInstant(to, ZoneOffset.UTC));
        }
    }

    /** The wire whitelist; any new column must be added here deliberately, never streamed through. */
    static Map<String, Object> toWireEntry(AuditInstanceRow row) {
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("entryType", row.entryType());
        entry.put("source", row.source());
        entry.put("id", row.entryId().toString());
        entry.put("action", row.action());
        entry.put("resourceType", row.resourceType());
        entry.put("resourceId", row.resourceId());
        entry.put("actorUserId", row.actorUserId() == null ? null : row.actorUserId().toString());
        entry.put("createdAt", row.createdAt());
        entry.put("requestId", row.requestId());
        if ("config_audit".equals(row.entryType())) {
            entry.put("environment", row.environment());
            entry.put("layer", row.layer());
            entry.put("domain", row.domain());
            entry.put("configKey", row.configKey());
            entry.put("detail", null);
        } else {
            entry.put("detail", redactDetail(row.details()));
        }
        return entry;
    }

    /**
     * Redact the free-text detail before it leaves CP. The stored row was already sanitized by
     * {@link AuditLogger#sanitize} on the normal write path, but the record may also carry older or
     * externally produced text, so the read side re-applies the same credential/bearer/assignment
     * patterns and then caps the length. A null/blank detail stays absent rather than "null" text.
     */
    static String redactDetail(String detail) {
        if (detail == null || detail.isBlank()) {
            return null;
        }
        String redacted = AuditLogger.sanitize(detail);
        if (redacted == null || redacted.isBlank()) {
            return null;
        }
        redacted = CREDENTIAL_OR_KEY_ASSIGNMENT.matcher(redacted)
                .replaceAll("$1$2$3$4***redacted***");
        return redacted.length() > MAX_DETAIL_CHARS
                ? redacted.substring(0, MAX_DETAIL_CHARS) + "..."
                : redacted;
    }

    private static AuditInstanceRow mapRow(ResultSet rs, int rowNum) throws SQLException {
        return new AuditInstanceRow(
                rs.getString("entry_type"),
                rs.getString("source"),
                rs.getObject("entry_id", UUID.class),
                rs.getString("action"),
                rs.getString("resource_type"),
                rs.getString("resource_id"),
                rs.getObject("actor_user_id", UUID.class),
                rs.getObject("on_behalf_of_user_id", UUID.class),
                rs.getObject("workspace_id", UUID.class),
                rs.getString("details"),
                instant(rs, "created_at"),
                rs.getString("request_id"),
                rs.getString("environment"),
                rs.getString("layer"),
                rs.getString("domain"),
                rs.getString("config_key"),
                null,
                null);
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        Timestamp value = rs.getTimestamp(column);
        return value == null ? null : value.toInstant();
    }

}
