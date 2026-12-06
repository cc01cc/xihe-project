package com.cc01cc.p.xihe.cp.calendar;

import com.cc01cc.p.xihe.cp.auth.AgentActingUserContextResolver;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.util.Optional;
import java.util.UUID;

/**
 * task-1920: derives the calendar subject only from a verified acting-user Run token.
 *
 * <p>A human request, a principal-partition Agent, or a workspace-partition Agent has no subject
 * partition. An acting-user Agent must present a verified run and the Session OWNER is the
 * subject; a missing or mismatched context is a 403, and no request body can supply it.</p>
 */
@Component
public class CalendarSubjectContextResolver {

    private final AgentActingUserContextResolver actingUsers;
    private final org.springframework.jdbc.core.JdbcTemplate jdbc;

    public CalendarSubjectContextResolver(AgentActingUserContextResolver actingUsers,
                                          org.springframework.jdbc.core.JdbcTemplate jdbc) {
        this.actingUsers = actingUsers;
        this.jdbc = jdbc;
    }

    public Optional<UUID> resolve(UUID agentPrincipalId) {
        if (agentPrincipalId == null) {
            return Optional.empty();
        }
        if (!isActingUserPartition(agentPrincipalId)) {
            return Optional.empty();
        }
        return actingUsers.resolveForPrincipal(agentPrincipalId)
                .map(AgentActingUserContextResolver.ActingUserContext::actingForUserId)
                .or(() -> {
                    throw forbidden();
                });
    }

    public boolean isActingUserPartition(UUID agentPrincipalId) {
        if (agentPrincipalId == null) {
            return false;
        }
        return jdbc.query("""
                SELECT data_partition FROM agent_principals WHERE id = ?
                """, (rs, rowNum) -> rs.getString("data_partition"), agentPrincipalId)
                .stream()
                .anyMatch(com.cc01cc.p.xihe.cp.entity.AgentPrincipal.DATA_PARTITION_ACTING_USER
                        ::equals);
    }

    private static CpApiException forbidden() {
        return new CpApiException(HttpStatus.FORBIDDEN, "CALENDAR_SUBJECT_CONTEXT_REQUIRED",
                "An acting-user Agent calendar write requires a verified acting-user context");
    }
}
