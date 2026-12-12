package com.cc01cc.p.xihe.cp.policy;

import java.util.List;

public final class GrantSources {
    public static final String DEFAULT = "default";
    public static final String DIRECT = "direct";
    public static final String PRESET = "preset";
    public static final String ASSIGNED = "assigned";
    public static final String SPAWN = "spawn";
    public static final String TEMPLATE = "template";
    public static final String CREDENTIAL_BINDING = "credential_binding";
    public static final String AGENT_DEFAULT = "agent_default";
    public static final String PLUGIN_BINDING = "plugin_binding";
    public static final String AGENT_OWNERSHIP = "agent_ownership";
    public static final String SESSION_TEMP = "session_temp";
    public static final List<String> EVALUATION_SOURCES = List.of(
            ASSIGNED, SPAWN, TEMPLATE, CREDENTIAL_BINDING, AGENT_DEFAULT, PLUGIN_BINDING);
    public static final List<String> WRITABLE_SOURCES = List.of(
            ASSIGNED, SPAWN, TEMPLATE, CREDENTIAL_BINDING, AGENT_DEFAULT, PLUGIN_BINDING);
    public static final String ORG_UNIT = OrgUnitGrantExpander.SOURCE;
    public static final String UNKNOWN = "unknown";
    public static final List<String> PROVENANCE_SOURCES = List.of(
            ASSIGNED, PRESET, SPAWN, TEMPLATE, CREDENTIAL_BINDING, AGENT_DEFAULT, PLUGIN_BINDING,
            ORG_UNIT, AGENT_OWNERSHIP);
    public static String provenanceSource(String raw) {
        return raw != null && PROVENANCE_SOURCES.contains(raw) ? raw : UNKNOWN;
    }
    private GrantSources() {
    }
}
