package com.cc01cc.p.xihe.cp.policy.repository;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public class OrgUnitMemberRepository {
    private static final String WS_OWNER = "WS_OWNER";
    public static final String KIND_HUMAN = "human";
    public static final String KIND_AGENT_PRINCIPAL = "agent_principal";
    public record CandidateRow(String memberKind, UUID memberId, String displayName, String origin) {}
    private final JdbcTemplate jdbc;
    public OrgUnitMemberRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }
    public Optional<UUID> findUnitOf(String memberKind, UUID memberId) {
        return jdbc.query(
                "SELECT org_unit_id FROM org_unit_members WHERE member_kind = ? AND member_id = ?",
                (rs, i) -> rs.getObject(1, UUID.class), memberKind, memberId)
                .stream().findFirst();
    }
    public void place(String memberKind, UUID memberId, UUID unitId) {
        jdbc.update("INSERT INTO org_unit_members (org_unit_id, member_kind, member_id) VALUES (?, ?, ?)"
                + " ON CONFLICT (member_kind, member_id) DO UPDATE SET org_unit_id = EXCLUDED.org_unit_id",
                unitId, memberKind, memberId);
    }
    public boolean remove(String memberKind, UUID memberId, UUID unitId) {
        return jdbc.update("DELETE FROM org_unit_members"
                + " WHERE member_kind = ? AND member_id = ? AND org_unit_id = ?",
                memberKind, memberId, unitId) > 0;
    }
    public List<CandidateRow> findUnassignedCandidates(String memberKind, String query) {
        String like = query == null || query.isBlank()
                ? null
                : "%" + query.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%";
        if (KIND_HUMAN.equals(memberKind)) {
            return jdbc.query(
                    "SELECT 'human' AS member_kind, u.id AS member_id, NULL::varchar AS origin,"
                            + " COALESCE(NULLIF(TRIM(u.username), ''), u.email, u.name) AS display_name"
                            + " FROM users u"
                            + " WHERE u.status = 'ACTIVE' AND u.deleted_at IS NULL"
                            + " AND NOT EXISTS (SELECT 1 FROM org_unit_members m"
                            + " WHERE m.member_kind = 'human' AND m.member_id = u.id)"
                            + " AND (?::text IS NULL OR COALESCE(NULLIF(TRIM(u.username), ''), u.email, u.name)"
                            + " ILIKE ?::text ESCAPE '\\')"
                            + " ORDER BY display_name, u.id",
                    (rs, i) -> new CandidateRow(rs.getString("member_kind"),
                            rs.getObject("member_id", UUID.class), rs.getString("display_name"),
                            rs.getString("origin")),
                    like, like);
        }
        if (KIND_AGENT_PRINCIPAL.equals(memberKind)) {
            return jdbc.query(
                    "SELECT 'agent_principal' AS member_kind, p.id AS member_id,"
                            + " p.origin AS origin, p.name AS display_name"
                            + " FROM agent_principals p"
                            + " WHERE p.disabled_at IS NULL"
                            + " AND NOT EXISTS (SELECT 1 FROM org_unit_members m"
                            + " WHERE m.member_kind = 'agent_principal' AND m.member_id = p.id)"
                            + " AND (?::text IS NULL OR p.name ILIKE ?::text ESCAPE '\\')"
                            + " ORDER BY p.name, p.id",
                    (rs, i) -> new CandidateRow(rs.getString("member_kind"),
                            rs.getObject("member_id", UUID.class), rs.getString("display_name"),
                            rs.getString("origin")),
                    like, like);
        }
        throw new IllegalArgumentException("unknown org_unit_members.member_kind: '" + memberKind + "'");
    }
    public int removeAll(String memberKind, UUID memberId) {
        return jdbc.update("DELETE FROM org_unit_members WHERE member_kind = ? AND member_id = ?",
                memberKind, memberId);
    }
    public List<UUID> ownedWorkspaceIds(String memberKind, UUID memberId) {
        String subjectType = "agent_principal".equals(memberKind) ? "agent_principal" : "user";
        return jdbc.query(
                "SELECT b.scope_id FROM grant_preset_bindings b JOIN grant_presets r ON r.id = b.role_id"
                        + " WHERE b.subject_type = ? AND b.subject_id = ?"
                        + " AND b.scope_type = 'workspace' AND r.name = ?"
                        + " ORDER BY b.scope_id",
                (rs, i) -> rs.getObject(1, UUID.class), subjectType, memberId, WS_OWNER);
    }
}
