package com.cc01cc.p.xihe.cp.provider;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * Keeps the static shape resolver honest against the registry.
 *
 * <p>{@link ApiTypeShapes} exists for consumers with no registry handle (durable/response
 * sanitizers). If it ever disagrees with {@code api-input-types.json}, a renamed or added apiType
 * would silently fall into the wrong masking/template family. This test makes that drift red.</p>
 */
class ApiTypeShapesRegistryParityTest {

    private final ApiInputTypeService types = new ApiInputTypeService(new ObjectMapper());

    @Test
    void everyRegistryEntryHasTheSameShapeInBothPlaces() {
        assertFalse(types.list().isEmpty(), "registry must not be empty");
        for (Map<String, Object> definition : types.list()) {
            String id = String.valueOf(definition.get("apiTypeId"));
            String declared = String.valueOf(definition.get("shape"));
            assertEquals(declared, ApiTypeShapes.of(id), "shape drift for " + id);
        }
        assertEquals(types.list().size(), ApiTypeShapes.registryShapes().size(),
                "ApiTypeShapes must declare exactly the registry ids (no stale entries)");
    }

    @Test
    void renamedIdIsGoneEverywhereWithNoAlias() {
        // D-1953: no compatibility layer before MVP. An id that is not declared resolves to
        // nothing at either layer, so a stale connection fails closed instead of borrowing a shape.
        // The removed literal is deliberately not spelled here; the exact set below is the guard.
        assertNull(ApiTypeShapes.of("legacy-responses-id"));
        assertFalse(ApiTypeShapes.isNativeChat("legacy-responses-id"));
        assertFalse(types.contains("legacy-responses-id", 1));
        assertFalse(ApiTypeShapes.registryShapes().containsKey("legacy-responses-id"));
    }

    @Test
    void unknownIdHasNoShape() {
        assertNull(ApiTypeShapes.of("not-an-api-type"));
        assertNull(ApiTypeShapes.of(null));
        assertFalse(ApiTypeShapes.isNativeChat("not-an-api-type"));
    }
}
