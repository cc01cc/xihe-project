package com.cc01cc.p.xihe.cp.auth;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.entity.AgentPrincipal;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Resolves a user-data partition only from a verified run and its persisted Session roster. */
@Component
public class AgentActingUserContextResolver {

    private static final String OWNER_PRIMARY_CONTEXT_SQL = """
            SELECT CAST(s.user_id AS UUID) AS acting_for_user_id
            FROM agent_run_tokens t
            JOIN chat_runs r
              ON r.id = t.run_id
             AND r.session_id = t.session_id
             AND r.agent_principal_id = t.agent_principal_id
             AND r.workspace_id IS NOT DISTINCT FROM t.workspace_id
            JOIN sessions s
              ON s.id = t.session_id
             AND s.workspace_id IS NOT DISTINCT FROM t.workspace_id
            JOIN session_participants owner_participant
              ON owner_participant.session_id = s.id
             AND owner_participant.role = 'OWNER'
             AND owner_participant.principal_kind = 'HUMAN'
             AND owner_participant.principal_id = CAST(s.user_id AS UUID)
             AND owner_participant.disabled_at IS NULL
            JOIN session_participants primary_agent
              ON primary_agent.session_id = s.id
             AND primary_agent.role = 'PRIMARY'
             AND primary_agent.principal_kind = 'AGENT'
             AND primary_agent.principal_id = r.agent_principal_id
             AND primary_agent.disabled_at IS NULL
            JOIN agent_principals p
              ON p.id = r.agent_principal_id
             AND p.data_partition = 'acting_user'
             AND p.disabled_at IS NULL
            JOIN users u
              ON u.id = CAST(s.user_id AS UUID)
             AND u.status = 'ACTIVE'
             AND u.deleted_at IS NULL
            WHERE t.id = :tokenId
              AND t.run_id = :runId
              AND t.session_id = :sessionId
              AND t.agent_principal_id = :agentPrincipalId
              AND t.workspace_id IS NOT DISTINCT FROM CAST(:workspaceId AS UUID)
              AND t.revoked_at IS NULL
              AND t.expires_at > CURRENT_TIMESTAMP
              AND r.status NOT IN ('succeeded', 'partial', 'failed', 'cancelled', 'ambiguous')
            """;

    private final NamedParameterJdbcTemplate jdbc;

    public AgentActingUserContextResolver(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Returns empty for principal/workspace partitions. For acting_user, the owner is derived
     * from the verified run's Session OWNER row after confirming the same Agent is PRIMARY.
     */
    @Transactional(readOnly = true)
    public Optional<ActingUserContext> resolveForPrincipal(UUID principalId) {
        if (principalId == null) {
            throw new IllegalArgumentException("principalId is required");
        }
        MapSqlParameterSource principalParameters = new MapSqlParameterSource("principalId", principalId);
        List<String> partitions = jdbc.query(
                "SELECT data_partition FROM agent_principals WHERE id = :principalId",
                principalParameters, (row, index) -> row.getString(1));
        if (partitions.isEmpty()) {
            throw new CpApiException(HttpStatus.NOT_FOUND, "AGENT_PRINCIPAL_NOT_FOUND",
                    "Agent principal not found");
        }
        if (!AgentPrincipal.DATA_PARTITION_ACTING_USER.equals(partitions.getFirst())) {
            return Optional.empty();
        }

        RunTokenContext run = AgentRunTokenAuthentication.contextOf(
                SecurityContextHolder.getContext().getAuthentication())
                .orElseThrow(AgentActingUserContextResolver::missingRunContext);
        if (!principalId.equals(run.agentPrincipalId())) {
            throw missingRunContext();
        }

        MapSqlParameterSource runParameters = new MapSqlParameterSource()
                .addValue("tokenId", run.tokenId())
                .addValue("runId", run.runId())
                .addValue("sessionId", run.sessionId())
                .addValue("workspaceId", run.workspaceId())
                .addValue("agentPrincipalId", principalId);
        List<UUID> actingForUsers = jdbc.query(
                OWNER_PRIMARY_CONTEXT_SQL,
                runParameters,
                (row, index) -> row.getObject("acting_for_user_id", UUID.class));
        if (actingForUsers.size() != 1) {
            throw missingRunContext();
        }

        return Optional.of(new ActingUserContext(
                actingForUsers.getFirst(), principalId, run.sessionId(), run.runId(), run.workspaceId()));
    }

    private static CpApiException missingRunContext() {
        return new CpApiException(HttpStatus.FORBIDDEN, "ACTING_USER_CONTEXT_REQUIRED",
                "The Agent run does not carry a valid acting-user Session context");
    }

    public record ActingUserContext(UUID actingForUserId, UUID agentPrincipalId,
                                    UUID sessionId, UUID runId, UUID workspaceId) {
    }
}
