package com.cc01cc.p.xihe.cp.policy.repository;

import java.util.Locale;

public enum OrgUnitKind {
    ROOT("root"),
    CENTRAL("central"),
    TEAM("team");
    private final String wire;
    OrgUnitKind(String wire) {
        this.wire = wire;
    }
    public String wire() {
        return wire;
    }
    public static OrgUnitKind parse(String value) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("org_units.kind must not be blank");
        }
        return switch (value.trim().toLowerCase(Locale.ROOT)) {
            case "root" -> ROOT;
            case "central" -> CENTRAL;
            case "team" -> TEAM;
            default -> throw new IllegalArgumentException("unknown org_units.kind: '" + value + "'");
        };
    }
    public boolean requiresNoParent() {
        return this == ROOT;
    }
    public boolean stopsGrantInheritance() {
        return this == CENTRAL;
    }
}
