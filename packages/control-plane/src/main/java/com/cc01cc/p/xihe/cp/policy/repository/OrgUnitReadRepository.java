package com.cc01cc.p.xihe.cp.policy.repository;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public class OrgUnitReadRepository {
    public record UnitRow(UUID id, UUID parentId, String name, String nameKey, String path, int depth,
                          String kind) {
        public UnitRow(UUID id, UUID parentId, String name, String nameKey, String path, int depth) {
            this(id, parentId, name, nameKey, path, depth, null);
        }
    }
    public record MembershipRow(UUID orgUnitId, String path) {}
    public record MemberRow(UUID orgUnitId, String memberKind, UUID memberId, String displayName,
                            String origin) {}
    private static final String UNIT_COLUMNS =
            "id, parent_id, name, name_key, path::text AS path, depth, kind";
    private final JdbcTemplate jdbc;
    public OrgUnitReadRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }
    public Optional<MembershipRow> findHumanMembership(UUID userId) {
        List<MembershipRow> rows = jdbc.query(
                "SELECT m.org_unit_id, u.path::text AS path FROM org_unit_members m"
                        + " JOIN org_units u ON u.id = m.org_unit_id"
                        + " WHERE m.member_kind = 'human' AND m.member_id = ?",
                (rs, i) -> new MembershipRow(rs.getObject(1, UUID.class), rs.getString(2)),
                userId);
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
    }
    public Optional<UnitRow> findUnit(UUID unitId) {
        List<UnitRow> rows = jdbc.query(
                "SELECT " + UNIT_COLUMNS + " FROM org_units WHERE id = ?",
                (rs, i) -> unit(rs), unitId);
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
    }
    public List<UnitRow> findChildren(UUID parentId) {
        if (parentId == null) {
            return jdbc.query(
                    "SELECT " + UNIT_COLUMNS + " FROM org_units WHERE parent_id IS NULL ORDER BY name, id",
                    (rs, i) -> unit(rs));
        }
        return jdbc.query(
                "SELECT " + UNIT_COLUMNS + " FROM org_units WHERE parent_id = ? ORDER BY name, id",
                (rs, i) -> unit(rs), parentId);
    }
    public List<UnitRow> findSubtree(String path) {
        return jdbc.query(
                "SELECT " + UNIT_COLUMNS + " FROM org_units WHERE path <@ ?::ltree ORDER BY path, id",
                (rs, i) -> unit(rs), path);
    }
    public List<UnitRow> searchByName(String q, String scopePath) {
        String like = "%" + q.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%";
        if (scopePath == null) {
            return jdbc.query(
                    "SELECT " + UNIT_COLUMNS + " FROM org_units WHERE name ILIKE ? ESCAPE '\\'"
                            + " ORDER BY path, id", (rs, i) -> unit(rs), like);
        }
        return jdbc.query(
                "SELECT " + UNIT_COLUMNS + " FROM org_units"
                        + " WHERE name ILIKE ? ESCAPE '\\' AND path <@ ?::ltree"
                        + " ORDER BY path, id", (rs, i) -> unit(rs), like, scopePath);
    }
    public java.util.Set<UUID> parentsOf(Collection<UUID> unitIds) {
        if (unitIds.isEmpty()) {
            return java.util.Set.of();
        }
        String placeholders = String.join(",", java.util.Collections.nCopies(unitIds.size(), "?"));
        return new java.util.HashSet<>(jdbc.queryForList(
                "SELECT DISTINCT parent_id FROM org_units WHERE parent_id IN (" + placeholders + ")",
                UUID.class, unitIds.toArray()));
    }
    public List<MemberRow> findMembers(UUID unitId, String unitPath, boolean includeDescendants) {
        String filter = includeDescendants
                ? "m.org_unit_id IN (SELECT id FROM org_units WHERE path <@ ?::ltree)"
                : "m.org_unit_id = ?";
        Object argument = includeDescendants ? unitPath : unitId;
        return jdbc.query(
                "SELECT m.org_unit_id, m.member_kind, m.member_id, p.origin AS origin,"
                        + " CASE WHEN m.member_kind = 'human'"
                        + " THEN COALESCE(NULLIF(TRIM(u.username), ''), u.email, u.name)"
                        + " ELSE p.name END AS display_name"
                        + " FROM org_unit_members m"
                        + " LEFT JOIN users u ON m.member_kind = 'human' AND u.id = m.member_id"
                        + " LEFT JOIN agent_principals p"
                        + " ON m.member_kind = 'agent_principal' AND p.id = m.member_id"
                        + " WHERE " + filter
                        + " ORDER BY m.member_kind, m.member_id",
                (rs, i) -> new MemberRow(
                        rs.getObject(1, UUID.class),
                        rs.getString(2),
                        rs.getObject(3, UUID.class),
                        rs.getString(5),
                        rs.getString(4)),
                argument);
    }
    private static UnitRow unit(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new UnitRow(
                rs.getObject("id", UUID.class),
                rs.getObject("parent_id", UUID.class),
                rs.getString("name"),
                rs.getString("name_key"),
                rs.getString("path"),
                rs.getInt("depth"),
                rs.getString("kind"));
    }
}
