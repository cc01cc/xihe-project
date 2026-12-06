package com.cc01cc.p.xihe.cp.trigger;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

/**
 * task-1913: the per-user decision-guard profile store.
 *
 * <p>The profile belongs to the user ({@code owner_user_id}); the executor principal
 * ({@code principal_id}) is replaceable. A missing or disabled profile is the same answer as
 * "no grant": the guard cannot speak for that user. Reads never widen access — every lookup is
 * keyed by both the represented user and the acting guard principal.</p>
 */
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

    /** Enabled profiles of one guard principal; the caller resolves the represented user. */
    public List<ProfileRow> enabledProfiles(UUID principalId) {
        return jdbc.query("""
                SELECT id, owner_user_id, principal_id, scope, preferences_json, confidence,
                       delegate_action_class, grant_ref, enabled
                FROM decision_guard_profiles
                WHERE principal_id = ? AND enabled
                ORDER BY owner_user_id
                """, PROFILE_ROW, principalId);
    }

    /** The one enabled profile of a guard for one represented user, or {@code null}. */
    public ProfileRow enabledProfileFor(UUID principalId, UUID ownerUserId) {
        List<ProfileRow> rows = jdbc.query("""
                SELECT id, owner_user_id, principal_id, scope, preferences_json, confidence,
                       delegate_action_class, grant_ref, enabled
                FROM decision_guard_profiles
                WHERE principal_id = ? AND owner_user_id = ? AND enabled
                """, PROFILE_ROW, principalId, ownerUserId);
        return rows.isEmpty() ? null : rows.getFirst();
    }

    /**
     * Upserts the profile of one guard for one user. The called user decides the enable switch;
     * this store never enables a profile on its own.
     */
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

    /** One profile row: {@code preferencesJson} stays raw JSON so the caller decides how to read it. */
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

        /** Confidence as a primitive; the DB CHECK already bounds it to [0,1]. */
        public double confidenceValue() {
            return confidence == null ? 0.0 : confidence.doubleValue();
        }

        /** The classes the user let this guard decide; never the whole catalog. */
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
