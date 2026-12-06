package com.cc01cc.p.xihe.cp.trigger;

import com.cc01cc.p.xihe.cp.event.TriggerTypes;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * task-1913: resolves the explicit {@code DECIDE_ON_BEHALF @ user:<id>} grant of a guard.
 *
 * <p><b>Who grants whom.</b> The grant is the user's, not the guard's: a guard principal is
 * created and owned by a human ({@code agent_principals.created_by_user_id}), and it may decide
 * only for that owner. Two durable facts must both exist:</p>
 *
 * <ol>
 *   <li>the user owned an enabled {@code decision / decide_on_behalf} subscription for this
 *       guard on the guard input event (V272's closed matrix), and</li>
 *   <li>the user's decision-guard profile names that grant and is enabled.</li>
 * </ol>
 *
 * <p>A shared guard (a principal whose owner is not the represented user) therefore has no
 * grant, which is what makes {@code basis_refs} unambiguous. A missing, disabled or
 * other-workspace subscription is "no grant", never a default allow.</p>
 */
@Repository
public class DecisionGuardGrantReader {

    private final JdbcTemplate jdbc;

    public DecisionGuardGrantReader(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * The enabled grants this guard may exercise for {@code onBehalfOfUserId} on this event.
     * One row per workspace; the caller narrows to the ask's workspace.
     */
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

    /**
     * The grant that lets this guard decide for exactly {@code onBehalfOfUserId} on this event
     * in this workspace. Everything is server-derived; a caller cannot ask for another user.
     */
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
