package com.cc01cc.p.xihe.cp.policy.repository;

import java.util.Locale;

/**
 * task-1909: the closed node-kind vocabulary for {@code org_units.kind}.
 *
 * <p>The three values are structural, not decorative:</p>
 *
 * <ul>
 *   <li>{@code root} — the tree root; a root row must carry this kind.</li>
 *   <li>{@code central} — the central group below the root. Its bindings are explicit authority
 *       for the central group itself; they do not inherit upward, and a member below it does not
 *       inherit the central group's grants. Grant expansion stops <b>at</b> this node.</li>
 *   <li>{@code team} — every ordinary business/guard group below a central group. The existing
 *       ancestor union applies unchanged here.</li>
 * </ul>
 *
 * <p><b>Why this constant lives beside the repositories and not in the wire view.</b> The stop
 * point is a storage/authorization fact: the recursive row read must know the value before the
 * wire projection exists. Keeping one parser here means a controller cannot invent a fourth
 * spelling, and a future column value outside this set fails closed rather than being rendered.</p>
 *
 * <p><b>Database enforcement.</b> {@code V275__task1909_org_unit_kind.sql} adds the column, the
 * default ({@code team}) and the {@code CHECK} this enum mirrors, plus
 * {@code uq_org_units_single_central}. The enum is the code-side spelling of the same closed set:
 * a stored value outside it is a bug (the CHECK or a writer produced it), which is why
 * {@link #parse} fails closed instead of defaulting to {@code team}.</p>
 */
public enum OrgUnitKind {
    ROOT("root"),
    CENTRAL("central"),
    TEAM("team");

    private final String wire;

    OrgUnitKind(String wire) {
        this.wire = wire;
    }

    /** The exact lowercase value stored in {@code org_units.kind} and exposed on the wire. */
    public String wire() {
        return wire;
    }

    /**
     * Parse a stored/wire value. Unknown or blank values are a bug (the CHECK constraint or the
     * writer produced them), so this fails closed instead of guessing {@code team}.
     */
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

    /** Root is the only kind whose parent must be absent; used by write-side validation. */
    public boolean requiresNoParent() {
        return this == ROOT;
    }

    /** A central group is the one node that stops ancestor grant inheritance. */
    public boolean stopsGrantInheritance() {
        return this == CENTRAL;
    }
}
