package com.cc01cc.p.xihe.cp.config;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * task-1859: the intersection of the declaration constraint and every applicable layer bound.
 *
 * <p>Only narrowing is representable: min takes the larger value, max takes the smaller value,
 * enums/allowlists intersect, and a pattern must be identical everywhere (two different regexes
 * cannot be composed safely). {@code boundsRevision} is the content hash, so a value change bumps
 * it without a global counter and without rewriting any user/workspace row.</p>
 */
public record ConfigEffectiveBounds(
        String key,
        BigDecimal min,
        BigDecimal max,
        Set<String> enumValues,
        Set<String> allowlist,
        String pattern,
        String mode,
        String revision,
        List<String> sources) {

    public ConfigEffectiveBounds {
        enumValues = enumValues == null ? null : Set.copyOf(enumValues);
        allowlist = allowlist == null ? null : Set.copyOf(allowlist);
        sources = sources == null ? List.of() : List.copyOf(sources);
    }

    /** A declaration with no layer bounds; still has a stable revision. */
    public static ConfigEffectiveBounds declaredOnly(ConfigKeyRegistry.KeyDecl declaration) {
        return intersect(declaration, List.of());
    }

    /**
     * Intersects the declaration with the applicable layer rows. The rows must already be filtered
     * to the addressed scope; the source label is {@code layer} or {@code layer:scope}.
     */
    public static ConfigEffectiveBounds intersect(
            ConfigKeyRegistry.KeyDecl declaration,
            List<LayerBound> bounds) {
        ConfigKeyRegistry.Constraint declared = declaration.constraint();
        BigDecimal min = declared == null ? null : declared.min();
        BigDecimal max = declared == null ? null : declared.max();
        Set<String> enumValues = declared == null || declared.enumValues() == null
                ? null : new LinkedHashSet<>(declared.enumValues());
        Set<String> allowlist = declared == null || declared.allowlist() == null
                ? null : new LinkedHashSet<>(declared.allowlist());
        String pattern = declared == null ? null : declared.pattern();
        String mode = declared == null ? "reject" : declared.mode();
        List<String> sources = new ArrayList<>();
        if (declared != null) {
            sources.add("declaration");
        }
        for (LayerBound bound : bounds) {
            if (bound.min() != null) {
                min = min == null || bound.min().compareTo(min) > 0 ? bound.min() : min;
            }
            if (bound.max() != null) {
                max = max == null || bound.max().compareTo(max) < 0 ? bound.max() : max;
            }
            if (bound.enumValues() != null) {
                enumValues = enumValues == null
                        ? new LinkedHashSet<>(bound.enumValues())
                        : intersectSets(enumValues, bound.enumValues());
            }
            if (bound.allowlist() != null) {
                allowlist = allowlist == null
                        ? new LinkedHashSet<>(bound.allowlist())
                        : intersectSets(allowlist, bound.allowlist());
            }
            if (bound.pattern() != null && !bound.pattern().isBlank()) {
                if (pattern == null) {
                    pattern = bound.pattern();
                } else if (!pattern.equals(bound.pattern())) {
                    throw new CpApiException(org.springframework.http.HttpStatus.CONFLICT,
                            "CONFIG_BOUNDS_INCOMPATIBLE",
                            declaration.key() + ": layer bounds carry two different patterns;"
                                    + " an effective bound cannot compose them");
                }
            }
            if ("clamp".equals(bound.mode())) {
                mode = "clamp";
            }
            sources.add(bound.source());
        }
        if (min != null && max != null && min.compareTo(max) > 0) {
            throw new CpApiException(org.springframework.http.HttpStatus.CONFLICT,
                    "CONFIG_BOUNDS_EMPTY",
                    declaration.key() + ": min=" + min + " is greater than max=" + max
                            + "; layer bounds narrow to an empty range");
        }
        if (enumValues != null && enumValues.isEmpty()) {
            throw new CpApiException(org.springframework.http.HttpStatus.CONFLICT,
                    "CONFIG_BOUNDS_EMPTY",
                    declaration.key() + ": enum intersection is empty");
        }
        return new ConfigEffectiveBounds(declaration.key(), min, max, enumValues, allowlist,
                pattern, mode, revision(min, max, enumValues, allowlist, pattern, mode), sources);
    }

    private static Set<String> intersectSets(Set<String> current, List<String> incoming) {
        Set<String> next = new LinkedHashSet<>(current);
        next.retainAll(incoming);
        return next;
    }

    private static String revision(BigDecimal min, BigDecimal max, Set<String> enumValues,
                                   Set<String> allowlist, String pattern, String mode) {
        StringBuilder canonical = new StringBuilder();
        canonical.append("min=").append(min == null ? "" : min.stripTrailingZeros().toPlainString())
                .append("\nmax=").append(max == null ? "" : max.stripTrailingZeros().toPlainString())
                .append("\nenum=").append(enumValues == null ? "" : sorted(enumValues))
                .append("\nallowlist=").append(allowlist == null ? "" : sorted(allowlist))
                .append("\npattern=").append(pattern == null ? "" : pattern)
                .append("\nmode=").append(mode);
        return ConfigSnapshotDigest.sha256(canonical.toString());
    }

    private static String sorted(Set<String> values) {
        List<String> copy = new ArrayList<>(values);
        copy.sort(String::compareTo);
        return String.join("\u0000", copy);
    }

    /** One layer's narrowing bound, before the intersection. */
    public record LayerBound(String layer, String scopeId, BigDecimal min, BigDecimal max,
                             List<String> enumValues, List<String> allowlist,
                             String pattern, String mode) {
        public String source() {
            return "-".equals(scopeId) ? layer : layer + ":" + scopeId;
        }
    }
}
