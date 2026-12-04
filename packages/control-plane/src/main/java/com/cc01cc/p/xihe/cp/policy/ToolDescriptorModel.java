package com.cc01cc.p.xihe.cp.policy;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * task-1857: pure descriptor/three-layer resolution.
 *
 * <p>No Spring, repository, policy authorization or MCP dependency lives here. The service
 * supplies the stored rows and validates the caller's scope; this model answers only:</p>
 *
 * <pre>sessionValue ?? workspaceDefault ?? instanceDefault</pre>
 *
 * <p>Workspace values may narrow but never widen the instance hard bounds. Session values may
 * only set a concrete value inside the effective workspace/instance bounds. A violation is a
 * 4xx, never a silent truncation.</p>
 */
public final class ToolDescriptorModel {

    public static final String LAYER_INSTANCE = ToolDescriptorRegistry.LEVEL_INSTANCE;
    public static final String LAYER_WORKSPACE = ToolDescriptorRegistry.LEVEL_WORKSPACE;
    public static final String LAYER_SESSION = ToolDescriptorRegistry.LEVEL_SESSION;

    private ToolDescriptorModel() {
    }

    public record DescriptorView(
            String id,
            String displayName,
            String description,
            String source,
            JsonNode parameterSchema,
            Map<String, Object> instanceDefaults,
            Map<String, Bound> hardBounds,
            List<String> configurableLevels,
            String capabilityAtom,
            boolean enabled,
            long revision) {
    }

    public record Bound(Long min, Long max, List<String> allowed,
                        boolean workspaceConfigurable, boolean sessionConfigurable, String unit) {
    }

    public record LayerState(
            String layer,
            Map<String, Object> values,
            Map<String, Bound> bounds,
            long revision) {
    }

    public record EffectiveValue(String toolId, String parameter, Object value,
                                 String sourceLayer, String valueSource) {
    }

    public record ResolvedTool(
            DescriptorView descriptor,
            Map<String, EffectiveValue> effectiveValues,
            List<LayerState> layers) {
    }

    public static class ValidationException extends IllegalArgumentException {
        private final String code;

        public ValidationException(String code, String message) {
            super(message);
            this.code = code;
        }

        public String code() {
            return code;
        }
    }

    public static DescriptorView descriptor(ToolDescriptorEntity entity, ObjectMapper json) {
        return new DescriptorView(
                entity.getId(), entity.getDisplayName(), entity.getDescription(), entity.getSource(),
                tree(json, entity.getParameterSchema(), "parameterSchema"),
                objectMap(tree(json, entity.getInstanceDefaults(), "instanceDefaults")),
                bounds(tree(json, entity.getHardBounds(), "hardBounds")),
                splitLevels(entity.getConfigurableLevels()),
                entity.getCapabilityAtom(), entity.isEnabled(), entity.getRevision());
    }

    public static LayerState layer(String layer, String valuesJson, String boundsJson,
                                   long revision, ObjectMapper json) {
        return new LayerState(layer,
                valuesJson == null ? Map.of() : objectMap(tree(json, valuesJson, "values")),
                boundsJson == null ? Map.of() : bounds(tree(json, boundsJson, "bounds")),
                revision);
    }

    /**
     * Compute the effective values and the layer each came from.
     *
     * @param instance instance-layer state (required)
     * @param workspace workspace-layer state (nullable)
     * @param session session-layer state (nullable)
     */
    public static ResolvedTool resolve(DescriptorView descriptor, LayerState instance,
                                       LayerState workspace, LayerState session,
                                       ObjectMapper json) {
        LayerState effectiveInstance = instance;
        if (instance != null && !descriptor.instanceDefaults().isEmpty()) {
            Map<String, Object> merged = new LinkedHashMap<>(descriptor.instanceDefaults());
            merged.putAll(instance.values());
            for (Map.Entry<String, Object> entry : instance.values().entrySet()) {
                if (entry.getValue() == null) {
                    merged.remove(entry.getKey());
                }
            }
            effectiveInstance = new LayerState(instance.layer(), merged,
                    instance.bounds(), instance.revision());
        }
        Map<String, Object> instanceValues =
                instance == null ? Map.of() : instance.values();
        List<LayerState> layers = new ArrayList<>();
        if (effectiveInstance != null) {
            layers.add(effectiveInstance);
        }
        if (workspace != null) {
            layers.add(workspace);
        }
        if (session != null) {
            layers.add(session);
        }

        Map<String, Bound> instanceBounds = effectiveInstance == null ? Map.of() : effectiveInstance.bounds();
        Map<String, Bound> workspaceBounds = workspace == null ? Map.of() : workspace.bounds();
        Map<String, Bound> effectiveBounds = new LinkedHashMap<>();
        for (Map.Entry<String, Bound> entry : descriptor.hardBounds().entrySet()) {
            effectiveBounds.put(entry.getKey(), entry.getValue());
        }
        for (Map.Entry<String, Bound> entry : instanceBounds.entrySet()) {
            effectiveBounds.merge(entry.getKey(), entry.getValue(),
                    (hard, narrower) -> narrow(hard, narrower, LAYER_INSTANCE));
        }
        for (Map.Entry<String, Bound> entry : workspaceBounds.entrySet()) {
            effectiveBounds.merge(entry.getKey(), entry.getValue(),
                    (hard, narrower) -> narrow(hard, narrower, LAYER_WORKSPACE));
        }
        validateValues(effectiveInstance == null ? Map.of() : effectiveInstance.values(), instanceBounds,
                descriptor.parameterSchema(), LAYER_INSTANCE, "instance");
        if (workspace != null) {
            validateValues(workspace.values(), effectiveBounds, descriptor.parameterSchema(),
                    LAYER_WORKSPACE, "workspaceDefault");
            // A workspace may touch only declared workspace-configurable parameters and must not
            // invent a bound for an undeclared parameter.
            for (String parameter : workspace.values().keySet()) {
                Bound hard = effectiveBounds.get(parameter);
                if (hard == null || !hard.workspaceConfigurable()) {
                    throw new ValidationException("TOOL_LEVEL_NOT_CONFIGURABLE",
                            "workspace cannot configure parameter " + parameter);
                }
            }
        }
        if (session != null) {
            validateValues(session.values(), effectiveBounds, descriptor.parameterSchema(),
                    LAYER_SESSION, "sessionValue");
            for (String parameter : session.values().keySet()) {
                Bound hard = effectiveBounds.get(parameter);
                if (hard == null || !hard.sessionConfigurable()) {
                    throw new ValidationException("TOOL_LEVEL_NOT_CONFIGURABLE",
                            "session cannot configure parameter " + parameter);
                }
            }
        }

        Map<String, EffectiveValue> effective = new LinkedHashMap<>();
        Set<String> parameterNames = new LinkedHashSet<>();
        descriptor.instanceDefaults().keySet().stream().sorted().forEach(parameterNames::add);
        effectiveBounds.keySet().stream().sorted().forEach(parameterNames::add);
        for (String parameter : parameterNames) {
            Object value = session == null ? null : session.values().get(parameter);
            if (value == null) {
                value = workspace == null ? null : workspace.values().get(parameter);
            }
            if (value == null) {
                value = effectiveInstance == null ? null : effectiveInstance.values().get(parameter);
            }
            if (value == null) {
                value = descriptor.instanceDefaults().get(parameter);
            }
            if (value == null) {
                continue;
            }
            String sourceLayer;
            String origin;
            if (session != null && layerValue(session.values(), parameter) != null) {
                sourceLayer = LAYER_SESSION;
                origin = "sessionValue";
            } else if (workspace != null && layerValue(workspace.values(), parameter) != null) {
                sourceLayer = LAYER_WORKSPACE;
                origin = "workspaceDefault";
            } else if (layerValue(instanceValues, parameter) != null) {
                sourceLayer = LAYER_INSTANCE;
                origin = "instanceValue";
            } else {
                sourceLayer = LAYER_INSTANCE;
                origin = "instanceDefault";
            }
            effective.put(parameter, new EffectiveValue(descriptor.id(), parameter, value,
                    sourceLayer, origin));
        }
        return new ResolvedTool(descriptor, effective, layers);
    }

    private static Object layerValue(Map<String, Object> values, String parameter) {
        return values.get(parameter);
    }

    private static Bound narrow(Bound hard, Bound requested, String layer) {
        long min = hard.min() == null ? Long.MIN_VALUE : hard.min();
        long max = hard.max() == null ? Long.MAX_VALUE : hard.max();
        if (requested.min() != null) {
            if (requested.min() < min) {
                throw new ValidationException("TOOL_BOUND_WIDENING",
                        layer + " min " + requested.min() + " is lower than the hard min " + min);
            }
            min = requested.min();
        }
        if (requested.max() != null) {
            if (requested.max() > max) {
                throw new ValidationException("TOOL_BOUND_WIDENING",
                        layer + " max " + requested.max() + " is higher than the hard max " + max);
            }
            max = requested.max();
        }
        if (min > max) {
            throw new ValidationException("TOOL_BOUND_INVALID",
                    layer + " min " + min + " exceeds max " + max);
        }
        List<String> allowed = hard.allowed();
        if (requested.allowed() != null && !requested.allowed().isEmpty()) {
            if (allowed.isEmpty()) {
                throw new ValidationException("TOOL_BOUND_WIDENING",
                        layer + " cannot define an allow-list when the hard descriptor has none");
            }
            if (!allowed.containsAll(requested.allowed())) {
                throw new ValidationException("TOOL_BOUND_WIDENING",
                        layer + " allowed values are not a subset of the hard allow-list");
            }
            allowed = requested.allowed();
        }
        return new Bound(min == Long.MIN_VALUE ? null : min,
                max == Long.MAX_VALUE ? null : max,
                allowed,
                layer.equals(LAYER_INSTANCE) ? requested.workspaceConfigurable() : hard.workspaceConfigurable(),
                layer.equals(LAYER_INSTANCE) ? requested.sessionConfigurable() : hard.sessionConfigurable(),
                requested.unit() == null ? hard.unit() : requested.unit());
    }

    private static void validateValues(Map<String, Object> values, Map<String, Bound> bounds,
                                      JsonNode schema, String layer, String field) {
        if (values == null || values.isEmpty()) {
            return;
        }
        JsonNode properties = schema.path("properties");
        for (Map.Entry<String, Object> entry : values.entrySet()) {
            String parameter = entry.getKey();
            if (!properties.has(parameter)) {
                throw new ValidationException("TOOL_PARAMETER_UNKNOWN",
                        field + "." + parameter + " is not declared by this tool descriptor");
            }
            Bound bound = bounds.get(parameter);
            Object value = entry.getValue();
            if (bound == null) {
                continue;
            }
            if (value instanceof Number number) {
                long longValue = number.longValue();
                if (number.doubleValue() != longValue) {
                    throw new ValidationException("TOOL_VALUE_INVALID",
                            field + "." + parameter + " must be an integer");
                }
                if (bound.min() != null && longValue < bound.min()) {
                    throw new ValidationException("TOOL_VALUE_BELOW_MIN",
                            field + "." + parameter + " " + longValue + " is below min " + bound.min());
                }
                if (bound.max() != null && longValue > bound.max()) {
                    throw new ValidationException("TOOL_VALUE_ABOVE_MAX",
                            field + "." + parameter + " " + longValue + " is above max " + bound.max());
                }
            } else if (value instanceof String text && !bound.allowed().isEmpty()) {
                if (!bound.allowed().contains(text)) {
                    throw new ValidationException("TOOL_VALUE_NOT_ALLOWED",
                            field + "." + parameter + " is not one of " + bound.allowed());
                }
            }
        }
    }

    private static JsonNode tree(ObjectMapper json, String raw, String field) {
        if (raw == null || raw.isBlank()) {
            return json.createObjectNode();
        }
        try {
            JsonNode tree = json.readTree(raw);
            if (tree == null || !tree.isObject()) {
                throw new ValidationException("TOOL_DESCRIPTOR_INVALID", field + " must be an object");
            }
            return tree;
        } catch (tools.jackson.core.JacksonException invalid) {
            throw new ValidationException("TOOL_DESCRIPTOR_INVALID", field + " is not valid JSON");
        }
    }

    private static Map<String, Object> objectMap(JsonNode node) {
        Map<String, Object> values = new LinkedHashMap<>();
        node.properties().forEach(entry ->
                values.put(entry.getKey(), jsonValue(entry.getValue())));
        return values;
    }

    private static Object jsonValue(JsonNode node) {
        if (node == null || node.isNull()) {
            return null;
        }
        if (node.isInt() || node.isLong()) {
            return node.asLong();
        }
        if (node.isNumber()) {
            return node.asDouble();
        }
        if (node.isBoolean()) {
            return node.asBoolean();
        }
        if (node.isTextual()) {
            return node.asText();
        }
        return node.toString();
    }

    /** Public for the service; the parsers stay in this one model. */
    public static Map<String, Object> values(JsonNode node) {
        return node == null || node.isNull() ? Map.of() : objectMap(node);
    }

    /** Public for the service; the parsers stay in this one model. */
    public static Map<String, Bound> bounds(JsonNode node) {
        return node == null || node.isNull() ? Map.of() : boundsFrom(node);
    }

    private static Map<String, Bound> boundsFrom(JsonNode node) {
        Map<String, Bound> bounds = new LinkedHashMap<>();
        node.properties().forEach(entry -> {
            JsonNode value = entry.getValue();
            bounds.put(entry.getKey(), new Bound(
                    value.has("min") ? value.path("min").asLong() : null,
                    value.has("max") ? value.path("max").asLong() : null,
                    value.has("allowed") ? stringList(value.get("allowed")) : List.of(),
                    value.path("workspaceConfigurable").asBoolean(false),
                    value.path("sessionConfigurable").asBoolean(false),
                    value.has("unit") ? value.path("unit").asText() : null));
        });
        return bounds;
    }

    private static List<String> stringList(JsonNode node) {
        if (node == null || !node.isArray()) {
            return List.of();
        }
        List<String> values = new ArrayList<>();
        node.forEach(value -> values.add(value.asText()));
        values.sort(Comparator.naturalOrder());
        return List.copyOf(values);
    }

    private static List<String> splitLevels(String raw) {
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        return java.util.Arrays.stream(raw.split(","))
                .map(String::trim)
                .filter(value -> !value.isEmpty())
                .toList();
    }

    public static String encodeValues(Map<String, Object> values, ObjectMapper json) {
        return canonical(values, json);
    }

    /** Canonical JSON for layer bounds; the wire/storage shape is a map of ToolBound objects. */
    public static String encodeBounds(Map<String, Bound> bounds, ObjectMapper json) {
        ObjectNode node = json.createObjectNode();
        if (bounds != null) {
            bounds.entrySet().stream()
                    .sorted(Map.Entry.comparingByKey())
                    .forEach(entry -> node.set(entry.getKey(), boundNode(entry.getValue(), json)));
        }
        try {
            return json.writeValueAsString(node);
        } catch (tools.jackson.core.JacksonException invalid) {
            throw new ValidationException("TOOL_SETTING_INVALID", "bounds cannot be encoded");
        }
    }

    private static ObjectNode boundNode(Bound bound, ObjectMapper json) {
        ObjectNode node = json.createObjectNode();
        if (bound.min() != null) {
            node.put("min", bound.min());
        }
        if (bound.max() != null) {
            node.put("max", bound.max());
        }
        ArrayNode allowed = node.putArray("allowed");
        bound.allowed().forEach(allowed::add);
        node.put("workspaceConfigurable", bound.workspaceConfigurable());
        node.put("sessionConfigurable", bound.sessionConfigurable());
        if (bound.unit() != null) {
            node.put("unit", bound.unit());
        }
        return node;
    }

    private static String canonical(Map<String, Object> values, ObjectMapper json) {
        ObjectNode node = json.createObjectNode();
        if (values != null) {
            values.entrySet().stream()
                    .sorted(Map.Entry.comparingByKey())
                    .forEach(entry -> node.set(entry.getKey(), json.valueToTree(entry.getValue())));
        }
        try {
            return json.writeValueAsString(node);
        } catch (tools.jackson.core.JacksonException invalid) {
            throw new ValidationException("TOOL_SETTING_INVALID", "settings cannot be encoded");
        }
    }
}
