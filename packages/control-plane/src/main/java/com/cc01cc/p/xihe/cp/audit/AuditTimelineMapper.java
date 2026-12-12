package com.cc01cc.p.xihe.cp.audit;

import org.springframework.jdbc.core.RowMapper;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

final class AuditTimelineMapper {
    static final RowMapper<Map<String, Object>> CHAT_RUN = (rs, rowNum) -> {
        Map<String, Object> event = base(rs, "from_status", "to_status");
        event.put("actorType", rs.getString("actor_type"));
        event.put("terminalOutcome", rs.getString("terminal_outcome"));
        event.put("errorCode", rs.getString("error_code"));
        return event;
    };
    static final RowMapper<Map<String, Object>> WORKSPACE_JOB = (rs, rowNum) -> {
        Map<String, Object> event = base(rs, "from_status", "to_status");
        event.put("cancelReason", rs.getString("cancel_reason"));
        event.put("errorCode", rs.getString("error_code"));
        return event;
    };
    static final RowMapper<Map<String, Object>> MCP_DISPATCH = (rs, rowNum) -> {
        Map<String, Object> event = base(rs, "from_status", "to_status");
        event.put("actorType", rs.getString("actor_type"));
        event.put("attemptId", uuid(rs.getObject("attempt_id", UUID.class)));
        return event;
    };
    static final RowMapper<Map<String, Object>> APPROVAL = (rs, rowNum) -> {
        Map<String, Object> event = base(rs, "from_state", "to_state");
        event.put("actorType", rs.getString("actor_type"));
        event.put("approved", rs.getObject("approved", Boolean.class));
        event.put("decisionKind", rs.getString("decision_kind"));
        return event;
    };
    private static Map<String, Object> base(ResultSet rs, String fromColumn, String toColumn)
            throws SQLException {
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("sequence", rs.getObject("sequence", Long.class));
        event.put("eventType", rs.getString("event_type"));
        event.put("fromStatus", rs.getString(fromColumn));
        event.put("toStatus", rs.getString(toColumn));
        event.put("createdAt", instant(rs, "created_at"));
        return event;
    }
    private static String uuid(UUID value) {
        return value == null ? null : value.toString();
    }
    private static String instant(ResultSet rs, String column) throws SQLException {
        Timestamp value = rs.getTimestamp(column);
        Instant instant = value == null ? null : value.toInstant();
        return instant == null ? null : instant.toString();
    }
    private AuditTimelineMapper() {
    }
}
