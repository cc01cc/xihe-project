package com.cc01cc.p.xihe.cp.trigger;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;
import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

@Repository
public class DecisionGuardProfileStore {
    private static final RowMapper<ProfileRow> PROFILE_ROW = (rs, rowNum) -> new ProfileRow(
            rs.getObject("id", UUID.class),
            rs.getObject("owner_user_id", UUID.class),
            rs.getObject("principal_id", UUID.class),
            rs.getString("scope"),
            rs.getString("preferences_json"),
            rs.getBigDecimal("confidence"),
            rs.getString("delegate_action_class"),
            rs.getString("grant_ref"),
            rs.getBoolean("enabled"));
    private final JdbcTemplate jdbc;
    public DecisionGuardProfileStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }
    public List<ProfileRow> enabledProfiles(UUID principalId) {
        return jdbc.query("""
                SELECT id, owner_user_id, principal_id, scope, preferences_json, confidence,
                       delegate_action_class, grant_ref, enabled
                FROM decision_guard_profiles
                WHERE principal_id = ? AND enabled
                ORDER BY owner_user_id
                """, PROFILE_ROW, principalId);
    }
    public ProfileRow enabledProfileFor(UUID principalId, UUID ownerUserId) {
        List<ProfileRow> rows = jdbc.query("""
                SELECT id, owner_user_id, principal_id, scope, preferences_json, confidence,
                       delegate_action_class, grant_ref, enabled
                FROM decision_guard_profiles
                WHERE principal_id = ? AND owner_user_id = ? AND enabled
                """, PROFILE_ROW, principalId, ownerUserId);
        return rows.isEmpty() ? null : rows.getFirst();
    }
    public ProfileRow upsert(UUID ownerUserId, UUID principalId, String scope,
                             String preferencesJson, BigDecimal confidence,
                             String delegateActionClasses, String grantRef, boolean enabled) {
        return jdbc.queryForObject("""
                INSERT INTO decision_guard_profiles (
                    owner_user_id, principal_id, scope, preferences_json, confidence,
                    delegate_action_class, grant_ref, enabled,
                    created_at, updated_at
                ) VALUES (?, ?, ?, ?::jsonb, ?, ?, ?, ?, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)
                ON CONFLICT (owner_user_id, principal_id)
                DO UPDATE SET scope = EXCLUDED.scope,
                              preferences_json = EXCLUDED.preferences_json,
                              confidence = EXCLUDED.confidence,
                              delegate_action_class = EXCLUDED.delegate_action_class,
                              grant_ref = EXCLUDED.grant_ref,
                              enabled = EXCLUDED.enabled,
                              updated_at = CURRENT_TIMESTAMP
                RETURNING id, owner_user_id, principal_id, scope, preferences_json,
                          confidence, delegate_action_class, grant_ref, enabled
                """, PROFILE_ROW, ownerUserId, principalId, scope, preferencesJson, confidence,
                delegateActionClasses, grantRef, enabled);
    }
    public record ProfileRow(
            UUID id,
            UUID ownerUserId,
            UUID principalId,
            String scope,
            String preferencesJson,
            BigDecimal confidence,
            String delegateActionClasses,
            String grantRef,
            boolean enabled) {
        public double confidenceValue() {
            return confidence == null ? 0.0 : confidence.doubleValue();
        }
        public java.util.Set<String> allowedActionClasses() {
            if (delegateActionClasses == null || delegateActionClasses.isBlank()) {
                return java.util.Set.of();
            }
            return java.util.Arrays.stream(delegateActionClasses.split(","))
                    .map(String::strip)
                    .filter(item -> !item.isEmpty())
                    .map(item -> item.toLowerCase(java.util.Locale.ROOT))
                    .collect(java.util.stream.Collectors.toUnmodifiableSet());
        }
    }
}
