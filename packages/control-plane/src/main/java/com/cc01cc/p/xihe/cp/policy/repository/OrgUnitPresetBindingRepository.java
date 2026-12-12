package com.cc01cc.p.xihe.cp.policy.repository;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import java.util.List;
import java.util.UUID;

@Repository
public class OrgUnitPresetBindingRepository {
    private final JdbcTemplate jdbc;
    public OrgUnitPresetBindingRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }
    public List<UUID> findRoleIds(UUID unitId) {
        return jdbc.query("SELECT role_id FROM org_unit_preset_bindings WHERE org_unit_id = ?"
                        + " ORDER BY role_id",
                (rs, i) -> rs.getObject(1, UUID.class), unitId);
    }
    public void replace(UUID unitId, List<UUID> roleIds, UUID grantedBy) {
        jdbc.update("DELETE FROM org_unit_preset_bindings WHERE org_unit_id = ?", unitId);
        for (UUID roleId : roleIds) {
            jdbc.update("INSERT INTO org_unit_preset_bindings (id, org_unit_id, role_id, granted_by)"
                            + " VALUES (?, ?, ?, ?)",
                    UUID.randomUUID(), unitId, roleId, grantedBy);
        }
    }
}
