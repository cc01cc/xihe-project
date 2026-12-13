package com.cc01cc.p.xihe.cp.policy.entity;

import jakarta.persistence.EmbeddedId;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import java.util.UUID;

@Entity
@Table(name = "grant_preset_atoms")
// OK: JPA @Entity — the no-arg constructor is required by the persistence spec
// and the others are convenience builders; Spring never instantiates entities,
// so @Autowired does not apply here
public class GrantPresetAtom {
    @EmbeddedId
    private GrantPresetAtomId id;
    public GrantPresetAtom() {
    }
    public GrantPresetAtom(GrantPresetAtomId id) {
        this.id = id;
    }
    public GrantPresetAtom(UUID roleId, String actionClass, String resourcePattern) {
        this.id = new GrantPresetAtomId(roleId, actionClass, resourcePattern);
    }
    public UUID roleId() {
        return id == null ? null : id.getRoleId();
    }
    public String actionClass() {
        return id == null ? null : id.getActionClass();
    }
    public String resourcePattern() {
        return id == null ? null : id.getResourcePattern();
    }
    public GrantPresetAtomId getId() { return id; }
    public void setId(GrantPresetAtomId id) { this.id = id; }
}
