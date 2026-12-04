package com.cc01cc.p.xihe.cp.config;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * task-1859: a declared bound plus per-layer narrowing, without a database or Spring context.
 *
 * <p>The acceptance ladder is the card's: instance max 500000 caps a Session desired 1000000;
 * raising instance to 900000 lets workspace 800000 win; raising it to 1200000 lets the Session
 * desired value survive unchanged.</p>
 */
class ConfigEffectiveBoundsTest {

    private static final ConfigKeyRegistry.KeyDecl RUN_MAX_TOKENS = new ConfigKeyRegistry.KeyDecl(
            "agent-config.runMaxTokens", "runMaxTokens", "int",
            new tools.jackson.databind.ObjectMapper().getNodeFactory().numberNode(500000),
            new ConfigKeyRegistry.Constraint(BigDecimal.ZERO, null, null, null, null, null,
                    "reject", null),
            java.util.Set.of("instance", "user", "workspace", "workspace-default"),
            true, false, true, true);

    @Test
    void instanceCapCutsSessionDesiredToTheCap() {
        ConfigEffectiveBounds effective = ConfigEffectiveBounds.intersect(RUN_MAX_TOKENS,
                List.of(bound(ConfigLayerResolver.LAYER_INSTANCE, "500000"),
                        bound(ConfigLayerResolver.LAYER_WORKSPACE, "800000")));
        assertEquals(new BigDecimal("500000"), effective.max());
    }

    @Test
    void raisingInstanceToNineHundredLetsWorkspaceCapWin() {
        ConfigEffectiveBounds effective = ConfigEffectiveBounds.intersect(RUN_MAX_TOKENS,
                List.of(bound(ConfigLayerResolver.LAYER_INSTANCE, "900000"),
                        bound(ConfigLayerResolver.LAYER_WORKSPACE, "800000")));
        assertEquals(new BigDecimal("800000"), effective.max());
    }

    @Test
    void raisingInstancePastDesiredLeavesTheDesiredValueAlone() {
        ConfigEffectiveBounds effective = ConfigEffectiveBounds.intersect(RUN_MAX_TOKENS,
                List.of(bound(ConfigLayerResolver.LAYER_INSTANCE, "1200000")));
        assertEquals(new BigDecimal("1200000"), effective.max());
    }

    @Test
    void revisionMovesWithTheBoundSetAndNotWithCallerIdentity() {
        ConfigEffectiveBounds first = ConfigEffectiveBounds.intersect(RUN_MAX_TOKENS,
                List.of(bound(ConfigLayerResolver.LAYER_INSTANCE, "500000")));
        ConfigEffectiveBounds same = ConfigEffectiveBounds.intersect(RUN_MAX_TOKENS,
                List.of(bound(ConfigLayerResolver.LAYER_INSTANCE, "500000")));
        ConfigEffectiveBounds raised = ConfigEffectiveBounds.intersect(RUN_MAX_TOKENS,
                List.of(bound(ConfigLayerResolver.LAYER_INSTANCE, "900000")));
        assertEquals(first.revision(), same.revision());
        assertNotEquals(first.revision(), raised.revision());
    }

    @Test
    void enumAndMinIntersectAndAnEmptyRangeIsRefused() {
        ConfigKeyRegistry.KeyDecl enumDecl = new ConfigKeyRegistry.KeyDecl(
                "agent-config.providerAudit", "providerAudit", "enum",
                new tools.jackson.databind.ObjectMapper().getNodeFactory().textNode("full"),
                new ConfigKeyRegistry.Constraint(null, null, List.of("full", "metadata", "off"),
                        null, null, null, "reject", null),
                java.util.Set.of("instance", "user", "workspace", "workspace-default"),
                true, false, true, true);
        ConfigEffectiveBounds effective = ConfigEffectiveBounds.intersect(enumDecl,
                List.of(new ConfigEffectiveBounds.LayerBound(
                        ConfigLayerResolver.LAYER_WORKSPACE, "-", null, null,
                        List.of("metadata", "off"), null, null, "reject")));
        assertEquals(java.util.Set.of("metadata", "off"), effective.enumValues());

        ConfigKeyRegistry.KeyDecl numeric = new ConfigKeyRegistry.KeyDecl(
                "agent-config.runMaxTurns", "runMaxTurns", "int",
                new tools.jackson.databind.ObjectMapper().getNodeFactory().numberNode(25),
                new ConfigKeyRegistry.Constraint(new BigDecimal("1"), new BigDecimal("100"),
                        null, null, null, null, "reject", null),
                java.util.Set.of("instance", "user", "workspace", "workspace-default"),
                true, false, true, true);
        assertThrows(CpApiException.class, () -> ConfigEffectiveBounds.intersect(numeric,
                List.of(new ConfigEffectiveBounds.LayerBound(
                        ConfigLayerResolver.LAYER_INSTANCE, "-", new BigDecimal("50"),
                        new BigDecimal("10"), null, null, null, "reject"))));
    }

    private static ConfigEffectiveBounds.LayerBound bound(String layer, String max) {
        return new ConfigEffectiveBounds.LayerBound(
                layer, "-", null, new BigDecimal(max), null, null, null, "reject");
    }
}
