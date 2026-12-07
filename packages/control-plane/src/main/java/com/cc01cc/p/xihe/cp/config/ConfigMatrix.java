package com.cc01cc.p.xihe.cp.config;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * DEV-003 / task-1862: classifies config declarations by their inheritance semantics.
 *
 * <p>The declaration table remains the only source of layer membership. This class adds a
 * fail-fast consistency check around that data: a top-level unit cannot split its layers or
 * session flags across nested rows, a guardrail cannot be session-overridable, and an
 * overridable value must have at least one inherited layer.</p>
 */
final class ConfigMatrix {

    enum KeyClass {
        GUARDRAIL,
        SESSION_ONLY,
        WHOLE_UNIT,
        COLLECTION,
        SCALAR
    }

    private ConfigMatrix() {}

    static KeyClass classify(ConfigKeyRegistry.KeyDecl row, Set<String> layers) {
        if (layers.equals(Set.of("instance"))) {
            return KeyClass.GUARDRAIL;
        }
        if (row.sessionSurface() && !row.sessionOverridable()) {
            return KeyClass.SESSION_ONLY;
        }
        if (isWholeUnit(row)) {
            return KeyClass.WHOLE_UNIT;
        }
        if ("array".equals(row.type())) {
            return KeyClass.COLLECTION;
        }
        return KeyClass.SCALAR;
    }

    private static boolean isWholeUnit(ConfigKeyRegistry.KeyDecl row) {
        return row.explicitOnly()
                || "json".equals(row.type())
                || ConfigPolicy.TEMPLATE_KEYS.contains(row.topLevelKey())
                || "context-templates".equals(row.domain());
    }

    static List<String> validate(List<ConfigKeyRegistry.KeyDecl> rows) {
        List<String> problems = new ArrayList<>();
        Map<String, Set<String>> layersByUnit = new LinkedHashMap<>();
        Map<String, Boolean> surfaceByUnit = new LinkedHashMap<>();
        Map<String, Boolean> overridableByUnit = new LinkedHashMap<>();
        for (ConfigKeyRegistry.KeyDecl row : rows) {
            String unit = row.domain() + "." + row.topLevelKey();
            Set<String> priorLayers = layersByUnit.putIfAbsent(unit, row.layers());
            if (priorLayers != null && !priorLayers.equals(row.layers())) {
                problems.add(unit + ": nested declarations disagree on layers");
            }
            Boolean priorSurface = surfaceByUnit.putIfAbsent(unit, row.sessionSurface());
            if (priorSurface != null && priorSurface != row.sessionSurface()) {
                problems.add(unit + ": nested declarations disagree on sessionSurface");
            }
            Boolean priorOverridable =
                    overridableByUnit.putIfAbsent(unit, row.sessionOverridable());
            if (priorOverridable != null && priorOverridable != row.sessionOverridable()) {
                problems.add(unit + ": nested declarations disagree on sessionOverridable");
            }
            if (row.sessionOverridable() && !row.sessionSurface()) {
                problems.add(unit + ": sessionOverridable requires sessionSurface");
            }
            if (row.sessionOverridable() && row.layers().equals(Set.of("instance"))) {
                problems.add(unit + ": an instance-only guardrail cannot be session-overridable");
            }
        }
        return problems;
    }
}
