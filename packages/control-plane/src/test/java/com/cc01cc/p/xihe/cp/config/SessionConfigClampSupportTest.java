package com.cc01cc.p.xihe.cp.config;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** task-1859: a creation-path cap is reported with desired, clampedBy and boundsRevision. */
class SessionConfigClampSupportTest {

    @Test
    void integerCapReturnsTheCappedEffectiveValue() {
        ConfigKeyRegistry.KeyDecl declaration = new ConfigKeyRegistry.KeyDecl(
                "agent-config.runMaxTokens", "runMaxTokens", "int",
                new ObjectMapper().getNodeFactory().numberNode(500000),
                new ConfigKeyRegistry.Constraint(BigDecimal.ZERO, null, null, null, null, null,
                        "reject", null),
                java.util.Set.of("instance", "user", "workspace", "workspace-default"),
                true, false, true, true);
        ConfigEffectiveBounds bounds = ConfigEffectiveBounds.intersect(declaration,
                List.of(new ConfigEffectiveBounds.LayerBound(
                        ConfigLayerResolver.LAYER_INSTANCE, "-", null, new BigDecimal("500000"),
                        null, null, null, "reject")));
        SessionConfigClampSupport.Clamped clamped = SessionConfigClampSupport.clampTopLevel(
                declaration, bounds, "1000000", "1000000", "session", true,
                Map.of(declaration.key(), bounds), new ObjectMapper());
        assertEquals("500000", clamped.value());
        assertEquals("1000000", clamped.desired());
        assertTrue(clamped.clamped());
        assertEquals("max", clamped.clampedBy());
    }
}
