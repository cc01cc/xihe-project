package com.cc01cc.p.xihe.cp.policy.repository;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;
import java.util.List;
import java.util.UUID;

@Repository
public class OrgUnitGrantRowsRepository {
    public record UnitRow(UUID id, String path, int depth, String kind) {
    }
    public record BindingRow(UUID orgUnitId, UUID roleId, String roleName, String actionClass,
                             String resourcePattern) {
    }
    private static final RowMapper<UnitRow> UNIT_MAPPER = (rs, rowNum) -> new UnitRow(
            rs.getObject("id", UUID.class), rs.getString("path"), rs.getInt("depth"),
            rs.getString("kind"));
    private static final RowMapper<BindingRow> BINDING_MAPPER = (rs, rowNum) -> new BindingRow(
            rs.getObject("org_unit_id", UUID.class), rs.getObject("role_id", UUID.class),
            rs.getString("role_name"), rs.getString("action_class"), rs.getString("resource_pattern"));
    private static final String MEMBER_CHAIN_CTE =
            "WITH RECURSIVE chain (id, parent_id, path, depth, kind) AS ("
                    + " SELECT own.id, own.parent_id, CAST(own.path AS VARCHAR), own.depth, own.kind"
                    + " FROM org_unit_members m"
                    + " JOIN org_units own ON own.id = m.org_unit_id"
                    + " WHERE m.member_kind = ? AND m.member_id = ?"
                    + " UNION ALL"
                    + " SELECT parent.id, parent.parent_id, CAST(parent.path AS VARCHAR), parent.depth,"
                    + " parent.kind"
                    + " FROM chain c"
                    + " JOIN org_units parent ON parent.id = c.parent_id"
                    + " WHERE c.kind <> 'central')";
    private static final String MEMBER_UNIT_CHAIN =
            MEMBER_CHAIN_CTE + " SELECT id, path, depth, kind FROM chain ORDER BY depth";
    private static final String BINDINGS_ON_MEMBER_CHAIN =
            MEMBER_CHAIN_CTE
                    + " SELECT b.org_unit_id AS org_unit_id, b.role_id AS role_id, r.name AS role_name,"
                    + " rp.action_class AS action_class, rp.resource_pattern AS resource_pattern"
                    + " FROM org_unit_preset_bindings b"
                    + " JOIN grant_presets r ON r.id = b.role_id"
                    + " LEFT JOIN grant_preset_atoms rp ON rp.role_id = b.role_id"
                    + " WHERE b.org_unit_id IN (SELECT id FROM chain)"
                    + " ORDER BY b.org_unit_id, r.name, rp.action_class";
    private final JdbcTemplate jdbc;
    public OrgUnitGrantRowsRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }
    public List<UnitRow> memberUnitChain(String memberKind, UUID memberId) {
        return jdbc.query(MEMBER_UNIT_CHAIN, UNIT_MAPPER, memberKind, memberId);
    }
    public List<BindingRow> bindingsOnMemberChain(String memberKind, UUID memberId) {
        return jdbc.query(BINDINGS_ON_MEMBER_CHAIN, BINDING_MAPPER, memberKind, memberId);
    }
}
