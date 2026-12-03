package com.cc01cc.p.xihe.cp.harness;

import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * Adapter registry with explicit availability instead of silently exposing
 * unfinished source kinds.
 */
@Service
public class HarnessAdapterRegistry {

    private static final List<KnownSource> KNOWN_SOURCES = List.of(
            new KnownSource("codex", "Codex Desktop", "CODEX_SESSIONS_NOT_FOUND"),
            new KnownSource("kilo", "Kilo", "SQLITE_READER_NOT_INTEGRATED"),
            new KnownSource("mimo", "MiMo", "SQLITE_READER_NOT_INTEGRATED"),
            new KnownSource("opencode", "OpenCode", "SQLITE_READER_NOT_INTEGRATED"),
            new KnownSource("dsh", "DeepSeek Harness", "ZSTD_READER_NOT_INTEGRATED"),
            new KnownSource("pi", "Pi", "PI_SESSIONS_NOT_FOUND"));

    private final Map<String, HarnessSourceAdapter> adapters;
    private final List<AdapterStatus> statuses;

    public HarnessAdapterRegistry(List<HarnessSourceAdapter> adapters) {
        this.adapters = new LinkedHashMap<>();
        for (HarnessSourceAdapter adapter : adapters) {
            String sourceKind = normalize(adapter.sourceKind());
            if (this.adapters.putIfAbsent(sourceKind, adapter) != null) {
                throw new IllegalArgumentException(
                        "Duplicate harness adapter: " + sourceKind);
            }
        }
        this.statuses = buildStatuses();
    }

    public List<AdapterStatus> statuses() {
        return statuses;
    }

    public List<HarnessSourceAdapter> availableAdapters() {
        return statuses.stream()
                .filter(AdapterStatus::available)
                .map(status -> adapters.get(status.sourceKind()))
                .toList();
    }

    public Optional<HarnessSourceAdapter> available(String sourceKind) {
        String normalized = normalize(sourceKind);
        return statuses.stream()
                .filter(status -> status.sourceKind().equals(normalized))
                .filter(AdapterStatus::available)
                .map(status -> adapters.get(status.sourceKind()))
                .findFirst();
    }

    public Optional<AdapterStatus> status(String sourceKind) {
        String normalized = normalize(sourceKind);
        return statuses.stream()
                .filter(status -> status.sourceKind().equals(normalized))
                .findFirst();
    }

    private List<AdapterStatus> buildStatuses() {
        List<AdapterStatus> result = new ArrayList<>();
        for (KnownSource known : KNOWN_SOURCES) {
            HarnessSourceAdapter adapter = adapters.get(known.sourceKind());
            if (adapter == null) {
                result.add(new AdapterStatus(
                        known.sourceKind(), known.label(), false, known.reason()));
                continue;
            }
            result.add(statusOf(adapter, known.label()));
        }
        adapters.values().stream()
                .filter(adapter -> KNOWN_SOURCES.stream()
                        .noneMatch(known -> known.sourceKind().equals(
                                normalize(adapter.sourceKind()))))
                .sorted(Comparator.comparing(adapter -> normalize(adapter.sourceKind())))
                .map(adapter -> statusOf(adapter, adapter.label()))
                .forEach(result::add);
        return List.copyOf(result);
    }

    private static AdapterStatus statusOf(HarnessSourceAdapter adapter, String fallbackLabel) {
        String label = adapter.label() == null || adapter.label().isBlank()
                ? fallbackLabel : adapter.label();
        boolean available = adapter.available();
        return new AdapterStatus(
                normalize(adapter.sourceKind()),
                label,
                available,
                available ? "" : safeReason(adapter.unavailableReason()));
    }

    private static String safeReason(String reason) {
        return reason == null || reason.isBlank() ? "SOURCE_UNAVAILABLE" : reason;
    }

    private static String normalize(String value) {
        return value == null ? "" : value.trim().toLowerCase(Locale.ROOT);
    }

    private record KnownSource(String sourceKind, String label, String reason) {
    }

    public record AdapterStatus(
            String sourceKind,
            String label,
            boolean available,
            String reason) {
    }
}
