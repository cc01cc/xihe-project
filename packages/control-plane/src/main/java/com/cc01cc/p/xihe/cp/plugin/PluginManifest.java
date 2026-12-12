package com.cc01cc.p.xihe.cp.plugin;

import tools.jackson.databind.JsonNode;

import java.util.List;

/**
 * The validated projection of a plugin manifest (version 1 of the manifest format; see
 * {@code plugins/official/official.kv-selftest/manifest.json} for a complete example).
 *
 * <p>Only the fields the registry needs are projected. {@link #raw()} keeps the parsed document so the
 * digest-verified JSON is what gets persisted into {@code plugins.manifest}; it is <b>not</b> a wire
 * type — {@code PluginView} carries the scalars.</p>
 */
public record PluginManifest(
        String id,
        String version,
        String digest,
        String source,
        String manifestVersion,
        List<Action> actions,
        List<String> requestedAtoms,
        Limits limits,
        JsonNode raw) {

    /** One declared action face (schema {@code $defs/action}). */
    public record Action(String name, String title, String actionClass, String resourceType) {}

    /** Declared execution quotas with the schema defaults filled in. */
    public record Limits(int timeoutMs, int maxConcurrency) {}
}
