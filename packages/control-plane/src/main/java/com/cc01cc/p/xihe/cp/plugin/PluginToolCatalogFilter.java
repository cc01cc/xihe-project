package com.cc01cc.p.xihe.cp.plugin;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

@Service
public class PluginToolCatalogFilter {
    private static final Logger log = LoggerFactory.getLogger(PluginToolCatalogFilter.class);
    public static final String FIELD_PLUGIN_ID = "pluginId";
    public static final String FIELD_VERSION = "version";
    public static final String FIELD_DIGEST = "digest";
    private final PluginRunCatalogSnapshotService snapshots;
    private final boolean enabled;
    public PluginToolCatalogFilter(PluginRunCatalogSnapshotService snapshots,
            @Value("${cp.plugin.enabled:false}") boolean enabled) {
        this.snapshots = Objects.requireNonNull(snapshots, "snapshots");
        this.enabled = enabled;
    }
    public FilterResult apply(String runId, List<Map<String, Object>> tools) {
        Objects.requireNonNull(tools, "tools");
        if (!enabled) {
            log.info("[LIFECYCLE] service=cp event=plugin_tool_catalog_filtered outcome=feature-off");
            return new FilterResult(List.copyOf(tools), tools.size(), 0, false);
        }
        if (runId == null || runId.isBlank()) {
            log.info("[LIFECYCLE] service=cp event=plugin_tool_catalog_filtered outcome=no-run-context"
                    + " tools={}", tools.size());
            return new FilterResult(List.copyOf(tools), tools.size(), 0, false);
        }
        Optional<PluginRunCatalogSnapshotService.PluginRunSnapshot> frozen =
                snapshots.snapshotForRun(runId);
        if (frozen.isEmpty()) {
            return dropAllPluginTools(runId, tools, "snapshot-absent");
        }
        List<Map<String, Object>> kept = new ArrayList<>();
        int dropped = 0;
        for (Map<String, Object> tool : tools) {
            ProvenanceTriple provenance = provenanceOrNull(tool);
            if (provenance == null) {
                kept.add(tool);
                continue;
            }
            if (provenance.malformed()) {
                dropped++;
                continue;
            }
            if (frozen.get().contains(provenance.pluginId(), provenance.version(),
                    provenance.digest())) {
                kept.add(tool);
            } else {
                dropped++;
            }
        }
        log.info("[LIFECYCLE] service=cp event=plugin_tool_catalog_filtered runId={} outcome=filtered"
                + " catalogVersion={} kept={} dropped={}", runId, frozen.get().catalogVersion(),
                kept.size(), dropped);
        return new FilterResult(List.copyOf(kept), kept.size(), dropped, true);
    }
    private FilterResult dropAllPluginTools(String runId, List<Map<String, Object>> tools,
            String outcome) {
        List<Map<String, Object>> kept = new ArrayList<>();
        int dropped = 0;
        for (Map<String, Object> tool : tools) {
            if (provenanceOrNull(tool) == null) {
                kept.add(tool);
            } else {
                dropped++;
            }
        }
        log.info("[LIFECYCLE] service=cp event=plugin_tool_catalog_filtered runId={} outcome={}"
                + " kept={} dropped={}", runId, outcome, kept.size(), dropped);
        return new FilterResult(List.copyOf(kept), kept.size(), dropped, true);
    }
    private static ProvenanceTriple provenanceOrNull(Map<String, Object> tool) {
        boolean hasAny = tool.containsKey(FIELD_PLUGIN_ID) || tool.containsKey(FIELD_VERSION)
                || tool.containsKey(FIELD_DIGEST);
        if (!hasAny) {
            return null;
        }
        String pluginId = textOf(tool.get(FIELD_PLUGIN_ID));
        String version = textOf(tool.get(FIELD_VERSION));
        String digest = textOf(tool.get(FIELD_DIGEST));
        boolean malformed = pluginId == null || version == null || digest == null;
        return new ProvenanceTriple(pluginId, version, digest, malformed);
    }
    private static String textOf(Object value) {
        if (!(value instanceof String text) || text.isBlank()) {
            return null;
        }
        return text;
    }
    public record FilterResult(List<Map<String, Object>> tools, int kept, int dropped,
            boolean applied) {
    }
    private record ProvenanceTriple(String pluginId, String version, String digest,
            boolean malformed) {
    }
}
