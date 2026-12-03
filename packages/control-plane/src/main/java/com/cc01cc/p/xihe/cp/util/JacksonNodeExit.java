package com.cc01cc.p.xihe.cp.util;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * PLAN-0633 C1 (D33-09): the explicit lowering path for JSON trees in response maps.
 *
 * <p>The CP keeps some JSON documents as Jackson 3 {@link JsonNode} values. When a response map
 * carries one of those trees, lower it to plain {@code Map}/{@code List}/scalars at the boundary so
 * the wire contract is explicit and independent of tree serialization details; {@code null} stays
 * {@code null}.
 *
 * <p>Rule: keep JSON trees out of response graphs unless the call site has deliberately projected
 * them (or lowered them through this class). The source-level Jackson 2 gate lives in
 * {@code Jackson3OnlySourceScanTest}.
 */
public final class JacksonNodeExit {

    /**
     * Mapper used by the single-argument overload. Lowering a node tree to {@code Map}/{@code List}/
     * scalars reads only the tree, never a mapper feature (no date binding, no unknown-property
     * policy), so this mapper cannot diverge from a caller's configured one — asserted by
     * {@code JacksonNodeExitTest}.
     */
    private static final ObjectMapper LOWERING = new ObjectMapper();

    private JacksonNodeExit() {}

    /**
     * Lowers one Jackson 3 node to plain JSON-compatible values.
     *
     * @param mapper the Jackson 3 mapper that owns the node (kept explicit: callers own the mapper
     *               configuration, this class owns the conversion rule)
     * @param node the node to lower; {@code null} and JSON {@code null} both map to {@code null}
     * @return a {@code Map}/{@code List}/scalar tree safe for Jackson serialisation
     */
    public static Object toDocument(ObjectMapper mapper, JsonNode node) {
        return node == null || node.isNull() ? null : mapper.convertValue(node, Object.class);
    }

    /**
     * Same rule, for call sites that hold no mapper — notably static helpers reached from tests
     * without a Spring context (e.g. {@code WorkspaceEnvironmentController.jobCapabilityView}).
     *
     * @param node the node to lower; {@code null} and JSON {@code null} both map to {@code null}
     * @return a {@code Map}/{@code List}/scalar tree safe for Jackson-3 serialisation
     */
    public static Object toDocument(JsonNode node) {
        return toDocument(LOWERING, node);
    }
}
