package com.cc01cc.p.xihe.cp.policy;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import org.springframework.http.HttpStatus;
import java.util.List;
import java.util.Set;

public final class PluginBindingAuthorization {
    public static final String CODE_PLUGIN_GRANT_DENIED = "PLUGIN_GRANT_DENIED";
    private static final List<String> ATOMS = List.of(
            ToolFaceRegistry.ACTION_PLUGIN_MANAGE,
            ToolFaceRegistry.ACTION_PLUGIN_BIND,
            ToolFaceRegistry.ACTION_PLUGIN_INVOKE,
            ToolFaceRegistry.ACTION_PLUGIN_DATA);
    private static final Set<String> KNOWN_ATOMS = Set.copyOf(ATOMS);
    private static final List<String> BUILTIN_DEFAULTS = List.of(ToolFaceRegistry.ACTION_PLUGIN_INVOKE);
    private PluginBindingAuthorization() {
    }
    public static List<String> pluginAtoms() {
        return ATOMS;
    }
    public static String requiredAtom(Op op) {
        return switch (op) {
            case INSTALL_OR_ENABLE -> ToolFaceRegistry.ACTION_PLUGIN_MANAGE;
            case BIND_TO_WORKSPACE -> ToolFaceRegistry.ACTION_PLUGIN_BIND;
            case INVOKE_TOOL_FACE -> ToolFaceRegistry.ACTION_PLUGIN_INVOKE;
            case ACCESS_DATA_PLANE -> ToolFaceRegistry.ACTION_PLUGIN_DATA;
        };
    }
    public static List<String> defaultAtoms(PluginSource source) {
        return switch (source) {
            case BUILTIN -> BUILTIN_DEFAULTS;
            case THIRD_PARTY -> List.of();
        };
    }
    public static Decision evaluate(List<GrantRow> held, String requiredAtom) {
        if (!KNOWN_ATOMS.contains(requiredAtom)) {
            throw new IllegalArgumentException("Unknown plugin atom: " + requiredAtom);
        }
        String canonicalRequired = AtomNames.action(requiredAtom);
        for (GrantRow row : held) {
            if (canonicalRequired.equals(AtomNames.action(row.actionClass()))
                    && GrantSources.EVALUATION_SOURCES.contains(row.source())) {
                return new Decision(true, requiredAtom, row.source());
            }
        }
        return new Decision(false, requiredAtom, null);
    }
    public static Decision require(List<GrantRow> held, String requiredAtom) {
        Decision decision = evaluate(held, requiredAtom);
        if (!decision.allowed()) {
            throw new CpApiException(HttpStatus.FORBIDDEN, CODE_PLUGIN_GRANT_DENIED,
                    "missing plugin grant: " + requiredAtom
                            + " (installing a plugin does not grant its use; a third-party plugin"
                            + " needs an explicit grant)");
        }
        return decision;
    }
    public enum Op {
        INSTALL_OR_ENABLE,
        BIND_TO_WORKSPACE,
        INVOKE_TOOL_FACE,
        ACCESS_DATA_PLANE
    }
    public enum PluginSource {
        BUILTIN,
        THIRD_PARTY
    }
    public record GrantRow(String actionClass, String source, String bindingId) {
    }
    public record Decision(boolean allowed, String actionClass, String matchedSource) {
    }
}
