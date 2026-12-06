package com.cc01cc.p.xihe.cp.agent;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

@Repository
public class AgentUserDataConsentStore {

    private static final RowMapper<ConsentRow> CONSENT_ROW = (rs, rowNum) -> new ConsentRow(
            rs.getObject("id", UUID.class),
            rs.getObject("agent_principal_id", UUID.class),
            rs.getString("resource_type"),
            rs.getString("resource_id"),
            rs.getTimestamp("granted_at").toInstant(),
            rs.getTimestamp("expires_at").toInstant(),
            rs.getTimestamp("revoked_at") == null ? null : rs.getTimestamp("revoked_at").toInstant());

    private final JdbcTemplate jdbc;

    public AgentUserDataConsentStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public List<ConsentRow> list(UUID targetUserId, UUID agentPrincipalId) {
        return jdbc.query("""
                SELECT id, agent_principal_id, resource_type, resource_id,
                       granted_at, expires_at, revoked_at
                FROM agent_user_data_consents
                WHERE target_user_id = ? AND agent_principal_id = ?
                ORDER BY granted_at DESC, id DESC
                """, CONSENT_ROW, targetUserId, agentPrincipalId);
    }

    public ConsentRow grant(UUID targetUserId, UUID agentPrincipalId, String resourceType,
                            String resourceId, Instant expiresAt) {
        return jdbc.queryForObject("""
                INSERT INTO agent_user_data_consents (
                    target_user_id, agent_principal_id, resource_type, resource_id,
                    granted_at, expires_at, updated_at
                ) VALUES (?, ?, ?, ?, CURRENT_TIMESTAMP, ?, CURRENT_TIMESTAMP)
                ON CONFLICT (target_user_id, agent_principal_id, resource_type, resource_id)
                    WHERE revoked_at IS NULL
                DO UPDATE SET granted_at = CURRENT_TIMESTAMP,
                              expires_at = EXCLUDED.expires_at,
                              updated_at = CURRENT_TIMESTAMP
                RETURNING id, agent_principal_id, resource_type, resource_id,
                          granted_at, expires_at, revoked_at
                """, CONSENT_ROW, targetUserId, agentPrincipalId, resourceType, resourceId,
                Timestamp.from(expiresAt));
    }

    public boolean revoke(UUID consentId, UUID targetUserId, UUID agentPrincipalId) {
        return !jdbc.query("""
                UPDATE agent_user_data_consents
                SET revoked_at = COALESCE(revoked_at, CURRENT_TIMESTAMP),
                    updated_at = CURRENT_TIMESTAMP
                WHERE id = ? AND target_user_id = ? AND agent_principal_id = ?
                RETURNING id
                """, (rs, rowNum) -> rs.getObject("id", UUID.class),
                consentId, targetUserId, agentPrincipalId).isEmpty();
    }

    public boolean hasValidConsent(UUID targetUserId, UUID agentPrincipalId,
                                   String resourceType, String resourceId) {
        Boolean found = jdbc.queryForObject("""
                SELECT EXISTS (
                    SELECT 1
                    FROM agent_user_data_consents
                    WHERE target_user_id = ?
                      AND agent_principal_id = ?
                      AND resource_type = ?
                      AND resource_id = ?
                      AND revoked_at IS NULL
                      AND granted_at <= CURRENT_TIMESTAMP
                      AND expires_at > CURRENT_TIMESTAMP
                )
                """, Boolean.class, targetUserId, agentPrincipalId, resourceType, resourceId);
        return Boolean.TRUE.equals(found);
    }

    public record ConsentRow(
            UUID consentId,
            UUID agentPrincipalId,
            String resourceType,
            String resourceId,
            Instant grantedAt,
            Instant expiresAt,
            Instant revokedAt) {
    }
}
