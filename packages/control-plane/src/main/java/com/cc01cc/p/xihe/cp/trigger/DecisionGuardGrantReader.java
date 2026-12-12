package com.cc01cc.p.xihe.cp.trigger;

import com.cc01cc.p.xihe.cp.event.TriggerTypes;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public class DecisionGuardGrantReader {
    private final JdbcTemplate jdbc;
    public DecisionGuardGrantReader(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }
    public List<DecisionGuardGrant> grantsFor(UUID guardPrincipalId,
                                              TriggerTypes.EventType eventType,
                                              UUID onBehalfOfUserId) {
        if (guardPrincipalId == null || eventType == null || onBehalfOfUserId == null) {
            return List.of();
        }
        return jdbc.query("""
                SELECT s.owner_principal_id::text, s.id::text, s.workspace_id::text
                FROM trigger_subscriptions s
                JOIN agent_principals p ON p.id = ?
                JOIN decision_guard_profiles g
                     ON g.owner_user_id = s.owner_principal_id
                    AND g.principal_id = s.created_by_principal_id
                WHERE s.owner_principal_kind = 'user'
                  AND s.owner_principal_id = ?
                  AND s.created_by_principal_kind = 'agent'
                  AND s.created_by_principal_id = ?
                  AND s.handler_kind = 'decision'
                  AND s.action_kind = 'decide_on_behalf'
                  AND s.event_type = ?
                  AND s.enabled
                  AND p.agent_owner_user_id = s.owner_principal_id
                  AND g.owner_user_id = s.owner_principal_id
                  AND g.enabled
                  AND g.grant_ref = s.id::text
                ORDER BY s.created_at
                """, (rs, rowNum) -> new DecisionGuardGrant(rs.getString(1), rs.getString(2),
                        rs.getString(3)), guardPrincipalId, onBehalfOfUserId, guardPrincipalId,
                eventType.wireName());
    }
    public Optional<DecisionGuardGrant> grantFor(UUID guardPrincipalId,
                                                 TriggerTypes.EventType eventType,
                                                 UUID workspaceId,
                                                 UUID onBehalfOfUserId) {
        if (workspaceId == null) {
            return Optional.empty();
        }
        return grantsFor(guardPrincipalId, eventType, onBehalfOfUserId).stream()
                .filter(grant -> workspaceId.toString().equals(grant.workspaceId()))
                .findFirst();
    }
}
