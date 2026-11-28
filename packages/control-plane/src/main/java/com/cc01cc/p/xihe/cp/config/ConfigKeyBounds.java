package com.cc01cc.p.xihe.cp.config;

import com.cc01cc.p.xihe.cp.config.ConfigKeyRegistry.Constraint;
import com.cc01cc.p.xihe.cp.config.ConfigKeyRegistry.KeyDecl;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

/**
 * task-1541 (DEV-017 §2): the declared bounds of one config meta row.
 *
 * <p>Why a projection over the declaration table instead of a per-row bound triple: a whole-unit
 * storage row ({@code model-config.defaults}) holds thirteen nested declarations, and the settings
 * UI edits them as <b>leaf fields</b> ({@code defaults.softThresholdPct}). One bound set on the
 * storage row would describe the parent and none of the leaves the user actually types into, so a
 * meta row carries one entry per declared key beneath it.</p>
 *
 * <p>{@code leaf} is the declaration key without its domain prefix — the exact spelling the meta row
 * keys are and the UI field keys use — so a client matches a field to its bounds by name and never
 * learns a second vocabulary. {@code key} stays the fully qualified declaration key for a client
 * that wants to compare it against a session snapshot entry.</p>
 *
 * <p>These are facts of the declaration table, never an inference: {@code min}/{@code max} are null
 * when the declaration does not bound that side (on an array type {@code max} is the item count),
 * and {@code unit} is null when the declaration carries no unit label. The write path validates the
 * same {@link Constraint} object, so a value inside a displayed range cannot be refused for bounds.</p>
 */
public record ConfigKeyBounds(String key, String leaf, BigDecimal min, BigDecimal max, String unit) {

    /** Every declared bound beneath one storage key, in declared-key order. */
    public static List<ConfigKeyBounds> of(String domain, String topLevelKey) {
        List<ConfigKeyBounds> bounds = new ArrayList<>();
        for (KeyDecl row : ConfigKeyRegistry.current().rows(domain)) {
            if (!row.topLevelKey().equals(topLevelKey) || row.constraint() == null) {
                continue;
            }
            Constraint constraint = row.constraint();
            bounds.add(new ConfigKeyBounds(row.key(), row.key().substring(domain.length() + 1),
                    constraint.min(), constraint.max(), constraint.unit()));
        }
        return List.copyOf(bounds);
    }
}
