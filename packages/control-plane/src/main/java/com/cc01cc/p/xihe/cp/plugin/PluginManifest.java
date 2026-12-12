package com.cc01cc.p.xihe.cp.plugin;

import tools.jackson.databind.JsonNode;
import java.util.List;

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
    public record Action(String name, String title, String actionClass, String resourceType) {}
    public record Limits(int timeoutMs, int maxConcurrency) {}
}
