package com.cc01cc.p.xihe.cp.policy.repository;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import java.util.List;
import java.util.UUID;

@Repository
public class OrgUnitWriteRepository {
    private final JdbcTemplate jdbc;
    public OrgUnitWriteRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }
    public void insert(UUID id, UUID parentId, String name, String path, int depth) {
        String kind = parentId == null ? "root" : "team";
        jdbc.update("INSERT INTO org_units (id, parent_id, name, path, depth, kind)"
                        + " VALUES (?, ?, ?, ?::ltree, ?, ?)",
                id, parentId, name, path, depth, kind);
    }
    public void rename(UUID id, String name) {
        jdbc.update("UPDATE org_units SET name = ?, name_key = NULL, updated_at = now() WHERE id = ?",
                name, id);
    }
    public void move(UUID id, UUID parentId, String newSelfPath, int newDepth, String oldSelfPath,
                     int depthDelta) {
        jdbc.update("UPDATE org_units"
                + " SET path = ?::ltree || subpath(path, nlevel(?::ltree)),"
                + "     depth = depth + ?, updated_at = now()"
                + " WHERE path <@ ?::ltree AND id <> ?",
                newSelfPath, oldSelfPath, depthDelta, oldSelfPath, id);
        jdbc.update("UPDATE org_units SET parent_id = ?, path = ?::ltree, depth = ?,"
                        + " kind = ?, updated_at = now() WHERE id = ?",
                parentId, newSelfPath, newDepth, parentId == null ? "root" : "team", id);
    }
    public int countChildren(UUID id) {
        Integer count = jdbc.queryForObject("SELECT count(*) FROM org_units WHERE parent_id = ?",
                Integer.class, id);
        return count == null ? 0 : count;
    }
    public int countMembers(UUID id) {
        Integer count = jdbc.queryForObject("SELECT count(*) FROM org_unit_members WHERE org_unit_id = ?",
                Integer.class, id);
        return count == null ? 0 : count;
    }
    public List<UUID> presetBindingIds(UUID id) {
        return jdbc.queryForList("SELECT role_id FROM org_unit_preset_bindings WHERE org_unit_id = ?",
                UUID.class, id);
    }
    public void delete(UUID id) {
        jdbc.update("DELETE FROM org_units WHERE id = ?", id);
    }
}
