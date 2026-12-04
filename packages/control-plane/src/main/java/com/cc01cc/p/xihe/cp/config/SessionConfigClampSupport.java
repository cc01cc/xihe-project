package com.cc01cc.p.xihe.cp.config;

import com.cc01cc.p.xihe.cp.config.ConfigKeyRegistry.KeyDecl;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

/**
 * task-1859: effective-bound clamping for one Session value.
 *
 * <p>Creation may keep the desired value and report {@code clamped=true}; edits answer a readable
 * rejection. This is the one place that knows how a min/max/enum/array bound becomes an effective
 * value, so the snapshot service never grows a second clamp implementation.</p>
 */
final class SessionConfigClampSupport {

    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    private SessionConfigClampSupport() {}

    static Clamped clampTopLevel(KeyDecl declaration, ConfigEffectiveBounds bounds, String raw,
                                 String desired, String source, boolean creating,
                                 java.util.Map<String, ConfigEffectiveBounds> boundsByKey,
                                 ObjectMapper objectMapper) {
        Clamped clamped = clamp(declaration, bounds, raw, desired, source, creating);
        if (!"json".equals(declaration.type())) {
            return clamped;
        }
        List<KeyDecl> children = ConfigKeyRegistry.current().rows(declaration.domain()).stream()
                .filter(row -> row.key().startsWith(declaration.key() + "."))
                .toList();
        if (children.isEmpty() || !clamped.value().trim().startsWith("{")) {
            return clamped;
        }
        try {
            JsonNode parsed = objectMapper.readTree(clamped.value());
            if (!(parsed instanceof ObjectNode object)) {
                return clamped;
            }
            boolean anyClamped = clamped.clamped();
            String clampedBy = clamped.clampedBy();
            String clampedFrom = clamped.clampedFrom();
            for (KeyDecl child : children) {
                String childPath = child.key().substring(declaration.key().length() + 1);
                JsonNode existing = path(object, childPath);
                if (existing == null || existing.isNull()) {
                    continue;
                }
                ConfigEffectiveBounds childBounds = boundsByKey.getOrDefault(
                        child.key(), ConfigEffectiveBounds.declaredOnly(child));
                Clamped childClamped = clamp(child, childBounds, existing.asText(),
                        existing.asText(), source, creating);
                if (childClamped.clamped()) {
                    setPath(object, childPath, childClamped.value());
                    anyClamped = true;
                    clampedBy = child.key();
                    clampedFrom = childClamped.clampedFrom();
                }
            }
            return new Clamped(object.toString(), clamped.desired(), source, anyClamped,
                    clampedBy, clampedFrom, clamped.boundsRevision());
        } catch (Exception malformed) {
            return clamped;
        }
    }

    static Clamped clamp(KeyDecl declaration, ConfigEffectiveBounds bounds, String raw,
                         String desired, String source, boolean creating) {
        if (raw == null || raw.isBlank()) {
            return new Clamped(raw, desired, source, false, null, null, bounds.revision());
        }
        if (("int".equals(declaration.type()) || "number".equals(declaration.type()))
                && (bounds.min() != null || bounds.max() != null)) {
            BigDecimal value;
            try {
                value = new BigDecimal(raw.trim());
            } catch (NumberFormatException notNumeric) {
                return creationOrReject(declaration, raw, desired, source, creating,
                        "is not a number; allowed " + range(bounds), bounds.revision());
            }
            if (bounds.min() != null && value.compareTo(bounds.min()) < 0) {
                return outOfRange(declaration, raw, desired, source, creating,
                        bounds.min(), "min", bounds);
            }
            if (bounds.max() != null && value.compareTo(bounds.max()) > 0) {
                return outOfRange(declaration, raw, desired, source, creating,
                        bounds.max(), "max", bounds);
            }
        }
        if (bounds.enumValues() != null && !bounds.enumValues().isEmpty()
                && !bounds.enumValues().contains(raw)) {
            return creationOrReject(declaration, raw, desired, source, creating,
                    "is not one of " + bounds.enumValues(), bounds.revision());
        }
        if ("array".equals(declaration.type()) && bounds.max() != null
                && raw.trim().startsWith("[")) {
            try {
                JsonNode array = OBJECT_MAPPER.readTree(raw);
                int max = bounds.max().intValue();
                if (array.isArray() && array.size() > max) {
                    if (creating) {
                        var trimmed = OBJECT_MAPPER.createArrayNode();
                        for (int i = 0; i < max; i++) {
                            trimmed.add(array.get(i));
                        }
                        return new Clamped(trimmed.toString(), desired, source, true,
                                "maxItems", raw, bounds.revision());
                    }
                    throw outOfRangeError(declaration, raw, source, bounds.max(), "maxItems", bounds);
                }
            } catch (CpApiException rejected) {
                throw rejected;
            } catch (Exception malformed) {
                return new Clamped(raw, desired, source, false, null, null, bounds.revision());
            }
        }
        return new Clamped(raw, desired, source, false, null, null, bounds.revision());
    }

    private static Clamped outOfRange(KeyDecl declaration, String raw, String desired, String source,
                                      boolean creating, BigDecimal limit, String bound,
                                      ConfigEffectiveBounds bounds) {
        if (creating) {
            return new Clamped(limit.stripTrailingZeros().toPlainString(), desired, source, true,
                    bound, raw, bounds.revision());
        }
        throw outOfRangeError(declaration, raw, source, limit, bound, bounds);
    }

    private static Clamped creationOrReject(KeyDecl declaration, String raw, String desired,
                                            String source, boolean creating, String reason,
                                            String revision) {
        if (!creating) {
            throw new CpApiException(org.springframework.http.HttpStatus.BAD_REQUEST,
                    "SESSION_CONFIG_OUT_OF_RANGE",
                    declaration.key() + "=" + raw + " " + reason
                            + "; source layer=" + source + ", mode=" + declaration.constraint().mode());
        }
        if (declaration.constraint() != null
                && declaration.constraint().enumValues() != null
                && !declaration.constraint().enumValues().isEmpty()) {
            return new Clamped(declaration.constraint().enumValues().get(0), desired, source,
                    true, "enum", raw, revision);
        }
        return new Clamped(raw, desired, source, false, null, null, revision);
    }

    static CpApiException outOfRangeError(KeyDecl declaration, String raw, String source,
                                          BigDecimal limit, String bound,
                                          ConfigEffectiveBounds bounds) {
        String allowed = limit == null ? bound : bound + "=" + limit.stripTrailingZeros().toPlainString();
        return new CpApiException(org.springframework.http.HttpStatus.BAD_REQUEST,
                "SESSION_CONFIG_OUT_OF_RANGE",
                declaration.key() + "=" + raw + " is outside the allowed " + allowed
                        + "; source layer=" + source + ", allowed range=" + range(bounds)
                        + ", boundsRevision=" + bounds.revision());
    }

    static String range(ConfigEffectiveBounds bounds) {
        List<String> parts = new ArrayList<>();
        if (bounds.min() != null) {
            parts.add("min=" + bounds.min().stripTrailingZeros().toPlainString());
        }
        if (bounds.max() != null) {
            parts.add("max=" + bounds.max().stripTrailingZeros().toPlainString());
        }
        if (bounds.enumValues() != null && !bounds.enumValues().isEmpty()) {
            parts.add("enum=" + bounds.enumValues());
        }
        return parts.isEmpty() ? "declared constraint" : String.join(", ", parts);
    }

    static void setPath(ObjectNode root, String path, String value) {
        int dot = path.indexOf('.');
        if (dot < 0) {
            root.put(path, value);
            return;
        }
        String head = path.substring(0, dot);
        JsonNode existing = root.get(head);
        ObjectNode child = existing instanceof ObjectNode object ? object : root.objectNode();
        root.set(head, child);
        setPath(child, path.substring(dot + 1), value);
    }

    static JsonNode path(ObjectNode root, String path) {
        JsonNode node = root;
        for (String part : path.split("\\.")) {
            if (node == null || !node.isObject()) {
                return null;
            }
            node = node.get(part);
        }
        return node;
    }

    record Clamped(String value, String desired, String source, boolean clamped,
                   String clampedBy, String clampedFrom, String boundsRevision) {}
}
