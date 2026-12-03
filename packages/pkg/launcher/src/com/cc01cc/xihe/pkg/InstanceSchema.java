package com.cc01cc.xihe.pkg;

import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Strict validator for the D-2001 instance.json shape. instance.schema.json is the published
 * contract; this class is the zero-dependency runtime enforcement used by the launcher.
 */
final class InstanceSchema {

    private static final Pattern UUID = Pattern.compile(
            "^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[1-5][0-9a-fA-F]{3}-[89abAB][0-9a-fA-F]{3}-[0-9a-fA-F]{12}$");
    private static final Pattern ROOT_ID = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$");
    private static final Set<String> ROOT_KEYS = Set.of(
            "schemaVersion", "instanceId", "purpose", "description", "dataRoot", "versions", "ports",
            "storageRoots", "labels", "notes");
    private static final Set<String> VERSION_KEYS = Set.of("app", "pg", "node", "mxc");
    private static final Set<String> PORT_KEYS = Set.of("ui", "cp", "agent", "runtime", "pg");
    private static final Set<String> STORAGE_KEYS = Set.of(
            "rootId", "kind", "path", "quotaBytes", "priority", "enabled");
    private static final Set<String> NOTE_KEYS = Set.of("id", "path", "text", "author", "createdAt");
    private static final Set<String> PURPOSES = Set.of("production", "test", "candidate");

    private InstanceSchema() {
    }

    static void validate(Map<String, Object> root) {
        exactKeys(root, ROOT_KEYS, "instance");
        if (InstanceJson.integer(root, "schemaVersion") != 1) {
            throw invalid("schemaVersion", "only version 1 is supported");
        }
        String instanceId = InstanceJson.string(root, "instanceId");
        if (!UUID.matcher(instanceId).matches()) {
            throw invalid("instanceId", "must be a canonical UUID");
        }
        String purpose = InstanceJson.string(root, "purpose");
        if (!PURPOSES.contains(purpose)) {
            throw invalid("purpose", "must be production, test or candidate");
        }
        if (InstanceJson.string(root, "description").length() > 4096) {
            throw invalid("description", "must be at most 4096 characters");
        }
        String dataRootValue = InstanceJson.string(root, "dataRoot");
        if (dataRootValue.isBlank()) {
            throw invalid("dataRoot", "must not be blank");
        }
        Path dataRoot = absolutePath(dataRootValue, "dataRoot");
        versions(InstanceJson.object(root, "versions"));
        ports(InstanceJson.object(root, "ports"));
        storageRoots(InstanceJson.array(root, "storageRoots"), dataRoot);
        labels(InstanceJson.object(root, "labels"));
        notes(InstanceJson.array(root, "notes"));
    }

    private static void versions(Map<String, Object> versions) {
        exactKeys(versions, VERSION_KEYS, "versions");
        for (String key : VERSION_KEYS) {
            String value = InstanceJson.string(versions, key);
            if (value.isBlank()) {
                throw invalid("versions." + key, "must not be blank");
            }
        }
    }

    private static void ports(Map<String, Object> ports) {
        exactKeys(ports, PORT_KEYS, "ports");
        Set<Long> seen = new HashSet<>();
        for (String key : PORT_KEYS) {
            long port = InstanceJson.integer(ports, key);
            if (port < 1 || port > 65_535) {
                throw invalid("ports." + key, "must be 1..65535");
            }
            if (!seen.add(port)) {
                throw invalid("ports", "must be distinct");
            }
        }
    }

    private static void storageRoots(List<Object> roots, Path dataRoot) {
        if (roots.isEmpty()) {
            throw invalid("storageRoots", "must contain the default root");
        }
        Set<String> ids = new HashSet<>();
        Set<Path> paths = new HashSet<>();
        boolean hasDefault = false;
        Path expectedDefault = dataRoot.resolve("data").resolve("blobs").normalize();
        for (Object item : roots) {
            if (!(item instanceof Map<?, ?> raw)) {
                throw invalid("storageRoots", "items must be objects");
            }
            @SuppressWarnings("unchecked")
            Map<String, Object> root = (Map<String, Object>) raw;
            exactKeys(root, STORAGE_KEYS, "storageRoots[]");
            String rootId = InstanceJson.string(root, "rootId");
            if (!ROOT_ID.matcher(rootId).matches()) {
                throw invalid("storageRoots[].rootId", "invalid root id");
            }
            if (!ids.add(rootId)) {
                throw invalid("storageRoots[].rootId", "must be unique");
            }
            String kind = InstanceJson.string(root, "kind");
            if (!"local".equals(kind)) {
                throw invalid("storageRoots[].kind", "only local is supported");
            }
            String pathValue = InstanceJson.string(root, "path");
            Path path = absolutePath(pathValue, "storageRoots[].path");
            if (!paths.add(path)) {
                throw invalid("storageRoots[].path", "must be unique after normalization");
            }
            if (InstanceJson.integer(root, "quotaBytes") <= 0) {
                throw invalid("storageRoots[].quotaBytes", "must be positive");
            }
            InstanceJson.integer(root, "priority");
            InstanceJson.bool(root, "enabled");
            hasDefault |= "default".equals(rootId);
            if ("default".equals(rootId) && !path.equals(expectedDefault)) {
                throw invalid("storageRoots[].path",
                        "default root must be <dataRoot>/data/blobs");
            }
        }
        if (!hasDefault) {
            throw invalid("storageRoots", "must contain rootId=default");
        }
        List<Path> normalized = List.copyOf(paths);
        for (int i = 0; i < normalized.size(); i++) {
            for (int j = i + 1; j < normalized.size(); j++) {
                Path left = normalized.get(i);
                Path right = normalized.get(j);
                if (left.startsWith(right) || right.startsWith(left)) {
                    throw invalid("storageRoots[].path",
                            "roots must not be the same directory or nested");
                }
            }
        }
    }

    private static void labels(Map<String, Object> labels) {
        for (Map.Entry<String, Object> entry : labels.entrySet()) {
            if (entry.getKey().isBlank() || !(entry.getValue() instanceof String value) || value.isBlank()) {
                throw invalid("labels", "keys and values must be non-empty strings");
            }
        }
    }

    private static void notes(List<Object> notes) {
        if (notes.size() > 50) {
            throw invalid("notes", "at most 50 notes");
        }
        Set<String> ids = new HashSet<>();
        for (Object item : notes) {
            if (!(item instanceof Map<?, ?> raw)) {
                throw invalid("notes", "items must be objects");
            }
            @SuppressWarnings("unchecked")
            Map<String, Object> note = (Map<String, Object>) raw;
            Set<String> keys = new HashSet<>(note.keySet());
            keys.remove("path");
            if (!NOTE_KEYS.containsAll(keys) || !keys.containsAll(Set.of("id", "text", "author", "createdAt"))) {
                throw invalid("notes[]", "must contain id,text,author,createdAt and optional path");
            }
            String id = InstanceJson.string(note, "id");
            if (id.isBlank()) {
                throw invalid("notes[].id", "must not be blank");
            }
            if (!ids.add(id)) {
                throw invalid("notes[].id", "must be unique");
            }
            String text = InstanceJson.string(note, "text");
            if (text.length() > 2048) {
                throw invalid("notes[].text", "must be at most 2048 characters");
            }
            InstanceJson.string(note, "author");
            InstanceJson.string(note, "createdAt");
            String path = InstanceJson.optionalString(note, "path");
            if (path != null && !validJsonPointer(path)) {
                throw invalid("notes[].path", "must be a JSON Pointer starting with /");
            }
        }
    }

    private static boolean validJsonPointer(String path) {
        if (!path.startsWith("/")) {
            return false;
        }
        for (int i = 0; i < path.length(); i++) {
            if (path.charAt(i) == '~') {
                if (i + 1 >= path.length()
                        || (path.charAt(i + 1) != '0' && path.charAt(i + 1) != '1')) {
                    return false;
                }
                i++;
            }
        }
        return true;
    }

    private static void exactKeys(Map<String, Object> object, Set<String> allowed, String label) {
        for (String key : object.keySet()) {
            if (!allowed.contains(key)) {
                throw invalid(label, "unknown key " + key);
            }
        }
        for (String key : allowed) {
            if (!object.containsKey(key) && !"notes".equals(label) && !"labels".equals(label)) {
                throw invalid(label, "missing key " + key);
            }
        }
    }

    private static IllegalArgumentException invalid(String field, String reason) {
        return new IllegalArgumentException(field + ": " + reason);
    }

    private static Path absolutePath(String raw, String field) {
        Path source;
        try {
            source = Path.of(raw);
        } catch (RuntimeException error) {
            throw invalid(field, "must be a valid absolute path");
        }
        if (!source.isAbsolute()) {
            throw invalid(field, "must be an absolute path");
        }
        for (Path segment : source) {
            if ("..".equals(segment.toString())) {
                throw invalid(field, "must not contain parent traversal");
            }
        }
        return source.toAbsolutePath().normalize();
    }
}
