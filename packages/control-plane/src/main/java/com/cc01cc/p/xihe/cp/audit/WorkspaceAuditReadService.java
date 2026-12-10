package com.cc01cc.p.xihe.cp.audit;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Read model for the workspace governance log.
 *
 * <p>Data source is the durable {@code audit_logs} relation, not the four-domain
 * {@code v_audit_entries} view. A row belongs to this read face only when its persisted
 * {@code workspace_id} is the requested workspace and its {@code audit_scope} is
 * {@code workspace} or historical {@code unattributed}; instance-scoped rows are excluded even if
 * they carry a workspace id.</p>
 *
 * <p>Authorization is the controller's {@link AuditWorkspaceAccess} membership gate. The service is
 * read-only and applies every filter as a SQL predicate (never a post-filter).</p>
 */
@Service
public class WorkspaceAuditReadService {

    private static final String COLUMNS = "id, action, resource_type, resource_id, user_id, "
            + "audit_scope, request_id, created_at, details";

    static final String ORDER_BY = " ORDER BY created_at DESC, id DESC";

    private static final String FROM = " FROM audit_logs";

    private final JdbcTemplate jdbcTemplate;

    public WorkspaceAuditReadService(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    /**
     * One paged result. {@code from} is inclusive and {@code to} is exclusive. {@code actorId}
     * maps to {@code audit_logs.user_id}; there is no separate actor column.
     */
    @Transactional(readOnly = true)
    public WorkspaceAuditListResponse list(UUID workspaceId, String action, UUID actorId,
                                           Instant from, Instant to, int page, int size) {
        if (from != null && to != null && !from.isBefore(to)) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "from must be before to");
        }
        ListFilter filter = listWhere(workspaceId, action, actorId, from, to);

        Long total = jdbcTemplate.queryForObject(
                "SELECT COUNT(*)" + FROM + filter.where(), Long.class,
                filter.params().toArray());
        long totalElements = total == null ? 0L : total;

        List<Object> pageParams = new ArrayList<>(filter.params());
        pageParams.add(size);
        pageParams.add((long) page * size);
        List<WorkspaceAuditEntry> entries = jdbcTemplate.query(
                "SELECT " + COLUMNS + FROM + filter.where() + ORDER_BY + " LIMIT ? OFFSET ?",
                WorkspaceAuditReadService::mapRow, pageParams.toArray());

        int totalPages = totalElements == 0L ? 0
                : (int) Math.ceil((double) totalElements / (double) size);
        return new WorkspaceAuditListResponse(entries, page, size, totalElements, totalPages);
    }

    /** Package-visible so a unit test can assert the SQL predicates rather than infer them. */
    static ListFilter listWhere(UUID workspaceId, String action, UUID actorId,
                                Instant from, Instant to) {
        List<String> clauses = new ArrayList<>();
        List<Object> params = new ArrayList<>();
        clauses.add("workspace_id = ?");
        params.add(workspaceId);
        clauses.add("audit_scope IN ('workspace', 'unattributed')");
        if (action != null) {
            clauses.add("action = ?");
            params.add(action);
        }
        if (actorId != null) {
            clauses.add("user_id = ?");
            params.add(actorId);
        }
        if (from != null) {
            clauses.add("created_at >= ?");
            params.add(OffsetDateTime.ofInstant(from, ZoneOffset.UTC));
        }
        if (to != null) {
            clauses.add("created_at < ?");
            params.add(OffsetDateTime.ofInstant(to, ZoneOffset.UTC));
        }
        return new ListFilter(" WHERE " + String.join(" AND ", clauses), List.copyOf(params));
    }

    record ListFilter(String where, List<Object> params) {}

    private static WorkspaceAuditEntry mapRow(ResultSet rs, int rowNum) throws SQLException {
        Timestamp createdAt = rs.getTimestamp("created_at");
        return new WorkspaceAuditEntry(
                rs.getObject("id", UUID.class),
                rs.getString("action"),
                rs.getString("resource_type"),
                rs.getString("resource_id"),
                rs.getObject("user_id", UUID.class),
                rs.getString("audit_scope"),
                rs.getString("request_id"),
                createdAt == null ? null : createdAt.toInstant(),
                AuditRedaction.redactDetail(rs.getString("details")));
    }
}
