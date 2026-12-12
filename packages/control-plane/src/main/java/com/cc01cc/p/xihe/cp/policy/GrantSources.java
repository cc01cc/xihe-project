package com.cc01cc.p.xihe.cp.policy;

import java.util.List;

/**
 * The {@code grants.source} vocabulary and the evaluation source set.
 *
 * <p>The DB constraint accepts every persisted value, but the code-side view is narrower:</p>
 *
 * <ul>
 *   <li>{@link #EVALUATION_SOURCES} — the sources whose atoms participate in a decision. It is
 *       deliberately a closed list: {@link #DEFAULT} and {@link #DIRECT} are <b>not</b> in it, so a
 *       row carrying an unrecognised source is inert rather than silently authorizing.</li>
 *   <li>{@link #DEFAULT} / {@link #DIRECT} — read-only constants for stored values that never
 *       participate in a decision; nothing writes them and nothing evaluates them.</li>
 * </ul>
 */
public final class GrantSources {

    /** The user default-set value; read-only, never evaluated. */
    public static final String DEFAULT = "default";
    /** The direct-grant value; read-only, never evaluated. */
    public static final String DIRECT = "direct";
    /**
     * The materialized union of a subject's preset bindings. <b>Never participates in a
     * decision.</b> It survives only in the provenance vocabulary (same approach as
     * {@link #SESSION_TEMP}) so a stored row that still carries it has an explainable origin; it is
     * absent from the {@link #EVALUATION_SOURCES} filter, and new writes use {@link #ASSIGNED}.
     */
    public static final String PRESET = "preset";
    /**
     * One imported preset atom, written by {@link PresetGrantMaterializer} on a binding change with
     * the source preset recorded as its {@code originPresetId} (for display and compare/realign
     * only — the origin never participates in evaluation). The subject may adjust the row
     * independently afterwards; a later preset change does not rewrite it.
     */
    public static final String ASSIGNED = "assigned";
    /** Agent-principal spawn snapshot. */
    public static final String SPAWN = "spawn";
    /** Agent-principal template snapshot. */
    public static final String TEMPLATE = "template";
    /** Credential binding atoms merged onto an agent principal. */
    public static final String CREDENTIAL_BINDING = "credential_binding";
    /** Frozen Session/principal default snapshot ({@code GrantDefaultService}). */
    public static final String AGENT_DEFAULT = "agent_default";

    /**
     * Atoms a plugin <b>binding</b> confers on its workspace, materialized by the binding write path
     * with the same frozen-snapshot semantics as
     * {@link #AGENT_DEFAULT}. The row belongs to one binding, so the atom is only meaningful
     * together with the binding identity that produced it — the audit answers "where did this hold
     * come from" with this source instead of guessing from a role name.
     */
    public static final String PLUGIN_BINDING = "plugin_binding";

    /**
     * The owner-derived grant source. The atom is not a stored role grant; it is
     * materialized from {@code agent_principals.agent_owner_user_id} at read time so a principal
     * transfer takes effect immediately and an agent can never hold its own governance atoms.
     */
    public static final String AGENT_OWNERSHIP = "agent_ownership";

    /**
     * The atoms of a live {@code session_temporary_grants} row. It is not in
     * {@link #EVALUATION_SOURCES} or {@link #WRITABLE_SOURCES} on purpose — this source never lives in
     * {@code grants} (the temporary token has its own table) and it must never be reconciled by
     * {@link PresetGrantMaterializer}, which owns the standing sources. The constant exists so a
     * decision explanation can attribute a matched atom to a temporary token instead of guessing.
     */
    public static final String SESSION_TEMP = "session_temp";

    /**
     * Sources whose atoms participate in a decision. {@code default}/{@code direct} are absent by
     * design: there is no second evaluation mechanism behind them.
     */
    public static final List<String> EVALUATION_SOURCES = List.of(
            ASSIGNED, SPAWN, TEMPLATE, CREDENTIAL_BINDING, AGENT_DEFAULT, PLUGIN_BINDING);

    /** Sources the product code may write. */
    public static final List<String> WRITABLE_SOURCES = List.of(
            ASSIGNED, SPAWN, TEMPLATE, CREDENTIAL_BINDING, AGENT_DEFAULT, PLUGIN_BINDING);

    /**
     * The {@code org_unit} label of in-memory expanded rows ({@code OrgUnitGrantExpander}).
     * It is <b>not</b> in {@link #EVALUATION_SOURCES} / {@link #WRITABLE_SOURCES} / the DB constraint
     * — such a row never enters {@code grants} — but it is part of the provenance vocabulary so a
     * label is never invented for it.
     */
    public static final String ORG_UNIT = OrgUnitGrantExpander.SOURCE;

    /**
     * The defensive provenance label. The source CHECK constraint plus {@code source NOT NULL} mean
     * a persisted row cannot reach this value; it exists for a mapping bug that hands an
     * out-of-vocabulary string to the read face, so the wire says "unknown" instead of silently
     * relabelling the row as a real source.
     */
    public static final String UNKNOWN = "unknown";

    /**
     * The labels grant-row provenance may carry: the persisted source values plus {@link #ORG_UNIT}
     * (in-memory only). {@code session_temp} is absent on purpose: it never lives in {@code grants}
     * (its own table). A value outside this list is reported as {@link #UNKNOWN}.
     */
    public static final List<String> PROVENANCE_SOURCES = List.of(
            ASSIGNED, PRESET, SPAWN, TEMPLATE, CREDENTIAL_BINDING, AGENT_DEFAULT, PLUGIN_BINDING,
            ORG_UNIT, AGENT_OWNERSHIP);

    /**
     * Normalise a stored/expanded {@code source} into a {@link #PROVENANCE_SOURCES} label.
     * Anything outside the vocabulary (including {@code null}) answers {@link #UNKNOWN} — never a
     * default such as {@link #PRESET}: a wrong label is worse than an honest "unknown".
     */
    public static String provenanceSource(String raw) {
        return raw != null && PROVENANCE_SOURCES.contains(raw) ? raw : UNKNOWN;
    }

    private GrantSources() {
    }
}
