package com.cc01cc.p.xihe.cp.harness;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Adapter/format support matrix for external harness history.
 *
 * <p>Four version axes stay separate: harness kind, source format family and
 * version, adapter version, and normalized projection schema version. The
 * registry is derived from the installed adapters instead of a second static
 * product list, so an adapter cannot silently claim a version it did not
 * declare.</p>
 */
public final class HarnessFormatRegistry {

    private final Map<String, AdapterFormat> formats;

    private HarnessFormatRegistry(Map<String, AdapterFormat> formats) {
        this.formats = Map.copyOf(formats);
    }

    public static HarnessFormatRegistry of(List<HarnessSourceAdapter> adapters) {
        Map<String, AdapterFormat> formats = new LinkedHashMap<>();
        for (HarnessSourceAdapter adapter : adapters) {
            AdapterFormat format = adapter.format();
            String kind = normalize(format.harnessKind());
            if (formats.putIfAbsent(kind, format) != null) {
                throw new IllegalArgumentException(
                        "Duplicate harness format declaration: " + kind);
            }
        }
        return new HarnessFormatRegistry(formats);
    }

    public List<AdapterFormat> matrix() {
        return formats.values().stream()
                .sorted((left, right) -> left.harnessKind().compareTo(right.harnessKind()))
                .toList();
    }

    public Resolution resolve(Detection detection) {
        if (detection == null) {
            return Resolution.unsupported("", "", null,
                    "HARNESS_FORMAT_UNSUPPORTED", "detection is missing");
        }
        AdapterFormat format = formats.get(normalize(detection.harnessKind()));
        if (format == null) {
            return Resolution.unsupported(detection.harnessKind(),
                    detection.formatFamily(), detection.formatVersion(),
                    "HARNESS_FORMAT_UNSUPPORTED", "no adapter is registered for this kind");
        }
        if (!format.family().equals(detection.formatFamily())) {
            return Resolution.unsupported(detection.harnessKind(),
                    detection.formatFamily(), detection.formatVersion(),
                    "HARNESS_FORMAT_UNSUPPORTED", "detected family is not declared by the adapter");
        }
        if (detection.confidence() != Confidence.HIGH) {
            return new Resolution(
                    Status.UNVERIFIED,
                    detection.harnessKind(),
                    detection.formatFamily(),
                    detection.formatVersion(),
                    format.adapterVersion(),
                    format.normalizedSchemaVersion(),
                    format.projectionDomain(),
                    Completeness.METADATA_ONLY,
                    "HARNESS_FORMAT_UNVERIFIED",
                    detection.evidence());
        }
        if (!format.supportedVersions().contains(detection.formatVersion())) {
            return Resolution.unsupported(detection.harnessKind(),
                    detection.formatFamily(), detection.formatVersion(),
                    "HARNESS_FORMAT_UNSUPPORTED",
                    "detected major version has no registered projection domain");
        }
        return new Resolution(
                Status.SUPPORTED,
                detection.harnessKind(),
                detection.formatFamily(),
                detection.formatVersion(),
                format.adapterVersion(),
                format.normalizedSchemaVersion(),
                format.projectionDomain(),
                Completeness.FULL,
                null,
                detection.evidence());
    }

    private static String normalize(String value) {
        return value == null ? "" : value.trim().toLowerCase(Locale.ROOT);
    }

    public enum Confidence {
        HIGH,
        LOW,
        UNVERIFIED
    }

    public enum Status {
        SUPPORTED,
        UNVERIFIED,
        UNSUPPORTED
    }

    public enum Completeness {
        FULL,
        PARTIAL,
        METADATA_ONLY
    }

    public record AdapterFormat(
            String harnessKind,
            String family,
            int version,
            String adapterVersion,
            String normalizedSchemaVersion,
            String projectionDomain,
            Set<Integer> supportedVersions,
            Set<String> capabilities) {

        public AdapterFormat {
            if (harnessKind == null || harnessKind.isBlank()) {
                throw new IllegalArgumentException("harnessKind is required");
            }
            if (family == null || family.isBlank()) {
                throw new IllegalArgumentException("format family is required");
            }
            if (version <= 0) {
                throw new IllegalArgumentException("format version must be positive");
            }
            if (adapterVersion == null || adapterVersion.isBlank()) {
                throw new IllegalArgumentException("adapter version is required");
            }
            if (normalizedSchemaVersion == null || normalizedSchemaVersion.isBlank()) {
                throw new IllegalArgumentException("normalized schema version is required");
            }
            if (projectionDomain == null || !projectionDomain.matches("[a-z0-9_]+")) {
                throw new IllegalArgumentException("projection domain must be a table prefix");
            }
            supportedVersions = supportedVersions == null
                    ? Set.of(version) : Set.copyOf(supportedVersions);
            capabilities = capabilities == null ? Set.of() : Set.copyOf(capabilities);
        }
    }

    public record Detection(
            String harnessKind,
            String formatFamily,
            int formatVersion,
            Confidence confidence,
            String evidence) {

        public Detection {
            confidence = confidence == null ? Confidence.UNVERIFIED : confidence;
            evidence = evidence == null ? "" : evidence;
        }

        public static Detection unverified(
                String harnessKind, String formatFamily, int formatVersion, String evidence) {
            return new Detection(harnessKind, formatFamily, formatVersion,
                    Confidence.UNVERIFIED, evidence);
        }
    }

    public record Resolution(
            Status status,
            String harnessKind,
            String formatFamily,
            Integer formatVersion,
            String adapterVersion,
            String normalizedSchemaVersion,
            String projectionDomain,
            Completeness completeness,
            String errorCode,
            String evidence) {

        static Resolution unsupported(
                String harnessKind,
                String formatFamily,
                Integer formatVersion,
                String errorCode,
                String evidence) {
            return new Resolution(
                    Status.UNSUPPORTED,
                    harnessKind,
                    formatFamily,
                    formatVersion,
                    "",
                    "",
                    "",
                    Completeness.METADATA_ONLY,
                    errorCode,
                    evidence);
        }
    }
}
