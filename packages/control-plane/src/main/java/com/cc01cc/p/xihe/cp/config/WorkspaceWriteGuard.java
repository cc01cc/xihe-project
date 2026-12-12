package com.cc01cc.p.xihe.cp.config;

import com.cc01cc.p.xihe.cp.policy.AtomNames;
import com.cc01cc.p.xihe.cp.policy.SystemGrantPresetCatalog;
import com.cc01cc.p.xihe.cp.policy.ToolFaceRegistry;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

public final class WorkspaceWriteGuard {
    public enum Requirement { // OK: value enum inside a static guard (no Spring stereotype on WorkspaceWriteGuard); the two constructors encode the atom-less READ floor, Spring never instantiates it
        READ,
        WRITE(ToolFaceRegistry.ACTION_WRITE_WORKSPACE_CONTENT),
        MANAGE(ToolFaceRegistry.ACTION_MANAGE_WORKSPACE_RUNTIME),
        SERVICE_CHECKED;
        private final String atom;
        Requirement() {
            this(null);
        }
        Requirement(String atom) {
            this.atom = atom;
        }
        public String atom() {
            return atom;
        }
    }
    private static final Map<String, String> ROLE_TO_PRESET = Map.of(
            "OWNER", SystemGrantPresetCatalog.WS_OWNER,
            "EDITOR", SystemGrantPresetCatalog.WS_EDITOR,
            "ADMIN", SystemGrantPresetCatalog.WS_EDITOR,
            "MEMBER", SystemGrantPresetCatalog.WS_EDITOR,
            "VIEWER", SystemGrantPresetCatalog.WS_VIEWER);
    private static final Map<String, Set<String>> PRESET_ATOMS = presetAtoms();
    private WorkspaceWriteGuard() {
    }
    public static Requirement requirement(String method, String uri) {
        String verb = method == null ? "" : method.toUpperCase();
        if ("GET".equals(verb) || "HEAD".equals(verb) || "OPTIONS".equals(verb)) {
            return Requirement.READ;
        }
        String path = normalize(uri);
        if (isPathAddressedSessionCreation(verb, path)) {
            return Requirement.READ;
        }
        if (isWorkspaceDelete(verb, path)) {
            return Requirement.SERVICE_CHECKED;
        }
        if (isOwnerOnly(verb, path)) {
            return Requirement.MANAGE;
        }
        if (isWorkspaceWrite(verb, path)) {
            return Requirement.WRITE;
        }
        return Requirement.READ;
    }
    private static boolean isPathAddressedSessionCreation(String verb, String path) {
        return "POST".equals(verb) && path.matches("^/api/v1/workspaces/[^/]+/sessions$");
    }
    public static boolean allows(String canonicalRole, Requirement requirement) {
        if (requirement == Requirement.SERVICE_CHECKED) {
            return true;
        }
        if (requirement == Requirement.READ) {
            return canonicalRole != null;
        }
        String atom = requirement.atom();
        return atom != null && atomsFor(canonicalRole).contains(AtomNames.action(atom));
    }
    public static Set<String> atomsFor(String canonicalRole) {
        String preset = canonicalRole == null ? null : ROLE_TO_PRESET.get(canonicalRole);
        return preset == null ? Set.of() : PRESET_ATOMS.getOrDefault(preset, Set.of());
    }
    private static Map<String, Set<String>> presetAtoms() {
        Map<String, Set<String>> byPreset = new LinkedHashMap<>();
        for (SystemGrantPresetCatalog.PresetSeed seed : SystemGrantPresetCatalog.presetSeeds()) {
            Set<String> atoms = new LinkedHashSet<>();
            for (SystemGrantPresetCatalog.AtomRef atom : seed.atoms()) {
                atoms.add(atom.actionClass());
            }
            byPreset.put(seed.name(), Set.copyOf(atoms));
        }
        return Map.copyOf(byPreset);
    }
    private static boolean isWorkspaceDelete(String verb, String path) {
        return "DELETE".equals(verb) && path.matches("^/api/v1/workspaces/[^/]+$");
    }
    private static boolean isOwnerOnly(String verb, String path) {
        if ("PATCH".equals(verb)) {
            if (path.matches("^/api/v1/workspaces/[^/]+$")) {
                return true;
            }
        }
        if ("PATCH".equals(verb) && path.matches("^/api/v1/workspaces/[^/]+/execution-mode$")) {
            return true;
        }
        return "POST".equals(verb) && path.matches("^/api/v1/workspaces/[^/]+/runtime/release$");
    }
    private static boolean isWorkspaceWrite(String verb, String path) {
        return path.startsWith("/api/v1/chat/")
                || path.equals("/api/v1/chat")
                || path.matches("^/api/v1/workspaces/[^/]+/.*")
                || path.startsWith("/api/v1/workspace-imports/")
                || path.startsWith("/api/v1/policy/")
                || path.equals("/api/v1/policy")
                || path.startsWith("/api/v1/agent-templates/")
                || path.equals("/api/v1/agent-templates")
                || path.equals("/api/v1/rag/ingest")
                || ("DELETE".equals(verb) && path.matches("^/api/v1/rag/documents/[^/]+$"));
    }
    private static String normalize(String uri) {
        if (uri == null || uri.isBlank()) {
            return "/";
        }
        int query = uri.indexOf('?');
        return query >= 0 ? uri.substring(0, query) : uri;
    }
}
