package com.cc01cc.xihe.pkg;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.DosFileAttributeView;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermission;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Shared, versioned runtime cache.
 *
 * <p>The shared cache stores immutable source trees. Instances may consume those trees through
 * ordinary per-instance copies. The copy is deliberate: a hard link would share one file record,
 * so any write through an instance view would corrupt the shared cache for every other instance.
 * Cache files are also hardened read-only on a best-effort basis; a failed hardening is reported
 * by the launcher instead of being silently ignored.</p>
 */
final class RuntimeCache {

    static final String MARKER = ".xh-runtime.json";
    static final String VIEW_MARKER = ".xh-runtime-view.json";
    static final Set<String> KINDS = Set.of("app", "pgsql", "node", "mxc");

    private final Path root;

    RuntimeCache(Path root) {
        this.root = root.toAbsolutePath().normalize();
    }

    Path root() {
        return root;
    }

    Path versionDir(String kind, String version) {
        return root.resolve(normalizeKind(kind)).resolve(normalizeVersion(version));
    }

    Result ensureVersion(String kind, String version, Path source, List<String> required)
            throws IOException {
        String safeKind = normalizeKind(kind);
        String safeVersion = normalizeVersion(version);
        List<String> requiredPaths = normalizeRequired(required);
        if (requiredPaths.isEmpty()) {
            throw new IllegalArgumentException(
                    "cache import requires at least one --required path");
        }
        Path target = versionDir(safeKind, safeVersion);
        if (verifyVersion(safeKind, safeVersion, requiredPaths)) {
            return new Result(target, true, hardenVersion(target));
        }
        if (Files.exists(target)) {
            quarantine(target, safeKind, safeVersion, "invalid");
        }
        if (source == null || !Files.isDirectory(source)) {
            throw new IOException("cache source is not a directory: " + source);
        }
        Path sourceRoot = source.toAbsolutePath().normalize();
        if (sourceRoot.startsWith(root) || root.startsWith(sourceRoot)) {
            throw new IOException("cache source must not overlap the shared cache root: " + source);
        }

        Path stagingRoot = root.resolve(safeKind).resolve(".staging");
        Files.createDirectories(stagingRoot);
        Path staging = stagingRoot.resolve(safeVersion + "-" + UUID.randomUUID());
        try {
            copyTree(source, staging);
            for (String relative : requiredPaths) {
                if (!Files.isRegularFile(staging.resolve(relative))) {
                    throw new IOException("cache source missing required file " + relative + ": " + source);
                }
            }
            Files.createDirectories(target.getParent());
            if (Files.exists(target)) {
                quarantine(target, safeKind, safeVersion, "race");
            }
            writeMarker(staging, safeKind, safeVersion, requiredPaths);
            atomicMove(staging, target);
            return new Result(target, false, hardenVersion(target));
        } finally {
            deleteTreeQuietly(staging);
            pruneEmpty(stagingRoot);
        }
    }

    boolean verifyVersion(String kind, String version, List<String> required) {
        String safeKind = normalizeKind(kind);
        String safeVersion = normalizeVersion(version);
        Path target = versionDir(safeKind, safeVersion);
        Path marker = target.resolve(MARKER);
        if (!Files.isDirectory(target) || !Files.isRegularFile(marker)) {
            return false;
        }
        try {
            String text = Files.readString(marker, StandardCharsets.UTF_8);
            if (!safeKind.equals(jsonString(text, "kind"))
                    || !safeVersion.equals(jsonString(text, "version"))) {
                return false;
            }
            Map<String, Object> document = InstanceJson.parse(text);
            Object stored = InstanceJson.get(document, "required");
            if (!(stored instanceof Map<?, ?> entries)) {
                return false;
            }
            if (entries.isEmpty()) {
                return false;
            }
            for (Map.Entry<?, ?> entry : entries.entrySet()) {
                if (!(entry.getKey() instanceof String relative)
                        || !(entry.getValue() instanceof String expected)
                        || !verifyFile(target, relative, expected)) {
                    return false;
                }
            }
            for (String relative : normalizeRequired(required)) {
                String expected = entries.get(relative) instanceof String value ? value : null;
                if (expected == null && !entries.containsKey(relative)) {
                    expected = jsonString(text, relative);
                }
                if (expected == null || !verifyFile(target, relative, expected)) {
                    return false;
                }
            }
            return true;
        } catch (IOException | RuntimeException error) {
            return false;
        }
    }

    private static boolean verifyFile(Path target, String relative, String expected) throws IOException {
        Path path = Path.of(relative).normalize();
        if (path.isAbsolute() || path.startsWith("..")) {
            return false;
        }
        Path file = target.resolve(path).normalize();
        return file.startsWith(target)
                && Files.isRegularFile(file)
                && expected.equalsIgnoreCase(sha256(file));
    }

    Path materializeDirectory(String kind, String version, Path sourceVersion, Path target)
            throws IOException {
        String safeKind = normalizeKind(kind);
        String safeVersion = normalizeVersion(version);
        Path source = sourceVersion.toAbsolutePath().normalize();
        if (viewMatches(target, safeKind, safeVersion, source)) {
            return target;
        }
        Files.createDirectories(target.getParent());
        Path staging = target.resolveSibling(target.getFileName() + ".tmp-" + UUID.randomUUID());
        try {
            copyTreeForView(source, staging);
            writeViewMarker(staging, safeKind, safeVersion, source);
            if (Files.exists(target)) {
                Path staleRoot = target.getParent().resolve(".stale");
                Files.createDirectories(staleRoot);
                atomicMove(target, staleRoot.resolve(target.getFileName() + "-" + Instant.now().toEpochMilli()));
            }
            atomicMove(staging, target);
            return target;
        } finally {
            deleteTreeQuietly(staging);
        }
    }

    boolean deleteIfUnreferenced(String kind, String version, Path instancesRoot) throws IOException {
        String safeKind = normalizeKind(kind);
        String safeVersion = normalizeVersion(version);
        List<String> refs = references(safeKind, safeVersion, instancesRoot);
        if (!refs.isEmpty()) {
            return false;
        }
        deleteVersion(safeKind, safeVersion);
        return true;
    }

    /**
     * Deletes a cache version after the caller has completed the authoritative reference check.
     *
     * <p>Reference discovery is intentionally separate from deletion: the launcher must scan its
     * manager database (including instance data roots outside the default instances directory),
     * while this class only owns the atomic quarantine step. Keeping the two steps separate avoids
     * a second, narrower reference scan that could miss a manager-owned external root.</p>
     */
    void deleteVersion(String kind, String version) throws IOException {
        String safeKind = normalizeKind(kind);
        String safeVersion = normalizeVersion(version);
        Path target = versionDir(safeKind, safeVersion);
        if (Files.exists(target)) {
            quarantine(target, safeKind, safeVersion, "deleted");
        }
    }

    List<String> references(String kind, String version, Path instancesRoot) throws IOException {
        String field = switch (normalizeKind(kind)) {
            case "app" -> "app";
            case "pgsql" -> "pg";
            case "node" -> "node";
            case "mxc" -> "mxc";
            default -> throw new IllegalArgumentException("unsupported cache kind: " + kind);
        };
        List<String> refs = new ArrayList<>();
        if (instancesRoot == null || !Files.isDirectory(instancesRoot)) {
            return refs;
        }
        try (Stream<Path> walk = Files.walk(instancesRoot, 3)) {
            for (Path manifest : walk
                    .filter(Files::isRegularFile)
                    .filter(path -> "instance.json".equals(path.getFileName().toString()))
                    .toList()) {
                try {
                    String text = Files.readString(manifest, StandardCharsets.UTF_8);
                    Map<String, Object> root = InstanceJson.parse(text);
                    String declared = InstanceJson.string(InstanceJson.object(root, "versions"), field);
                    if (version.equals(declared)) {
                        String id = InstanceJson.string(root, "instanceId");
                        refs.add(id == null || id.isBlank() ? manifest.getParent().getFileName().toString() : id);
                    }
                } catch (IOException | RuntimeException ignored) {
                    // A corrupt instance manifest is not allowed to authorize deletion.
                    refs.add(manifest.getParent().getFileName().toString() + "(unreadable)");
                }
            }
        }
        return refs;
    }

    private boolean viewMatches(Path target, String kind, String version, Path source) {
        Path marker = target.resolve(VIEW_MARKER);
        if (!Files.isDirectory(target) || !Files.isRegularFile(marker)) {
            return false;
        }
        try {
            String text = Files.readString(marker, StandardCharsets.UTF_8);
            return kind.equals(jsonString(text, "kind"))
                    && version.equals(jsonString(text, "version"))
                    && source.toString().equals(jsonString(text, "source"))
                    && sourceFingerprint(source).equals(jsonString(text, "sourceFingerprint"));
        } catch (IOException | RuntimeException error) {
            return false;
        }
    }

    private void writeMarker(Path directory, String kind, String version, List<String> required)
            throws IOException {
        StringBuilder json = new StringBuilder();
        json.append("{\n");
        json.append("  \"schemaVersion\": 1,\n");
        json.append("  \"kind\": ").append(quote(kind)).append(",\n");
        json.append("  \"version\": ").append(quote(version)).append(",\n");
        json.append("  \"createdAt\": ").append(quote(Instant.now().toString())).append(",\n");
        json.append("  \"required\": {\n");
        List<String> entries = new ArrayList<>();
        for (String relative : required) {
            entries.add("    " + quote(relative) + ": " + quote(sha256(directory.resolve(relative))));
        }
        json.append(String.join(",\n", entries)).append("\n  }\n}\n");
        Files.writeString(directory.resolve(MARKER), json.toString(), StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
    }

    private void writeViewMarker(Path directory, String kind, String version, Path source)
            throws IOException {
        String json = String.join(System.lineSeparator(),
                "{",
                "  \"schemaVersion\": 1,",
                "  \"kind\": " + quote(kind) + ",",
                "  \"version\": " + quote(version) + ",",
                "  \"source\": " + quote(source.toString()) + ",",
                "  \"sourceFingerprint\": " + quote(sourceFingerprint(source)) + ",",
                "  \"createdAt\": " + quote(Instant.now().toString()),
                "}",
                "");
        Files.writeString(directory.resolve(VIEW_MARKER), json, StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
    }

    private void copyTree(Path source, Path target) throws IOException {
        List<Path> entries;
        try (Stream<Path> walk = Files.walk(source)) {
            entries = walk.sorted().toList();
        }
        for (Path entry : entries) {
            Path relative = source.relativize(entry);
            if (relative.toString().isBlank()) {
                continue;
            }
            if (Files.isSymbolicLink(entry)) {
                throw new IOException("runtime cache source contains a symbolic link: " + entry);
            }
            Path destination = target.resolve(relative);
            if (Files.isDirectory(entry)) {
                Files.createDirectories(destination);
                continue;
            }
            if (MARKER.equals(entry.getFileName().toString())
                    || VIEW_MARKER.equals(entry.getFileName().toString())) {
                continue;
            }
            Files.createDirectories(destination.getParent());
            Files.copy(entry, destination, StandardCopyOption.COPY_ATTRIBUTES);
        }
    }

    /**
     * Copies a cache version into an instance-owned view.
     *
     * <p>Attributes are intentionally not copied: the shared cache is read-only, while the view
     * must stay writable for the instance runtime. The file content is duplicated, which costs
     * disk space but guarantees that no instance write can reach the shared cache.</p>
     */
    private void copyTreeForView(Path source, Path target) throws IOException {
        List<Path> entries;
        try (Stream<Path> walk = Files.walk(source)) {
            entries = walk.sorted().toList();
        }
        for (Path entry : entries) {
            Path relative = source.relativize(entry);
            if (relative.toString().isBlank()) {
                continue;
            }
            if (Files.isSymbolicLink(entry)) {
                throw new IOException("runtime cache source contains a symbolic link: " + entry);
            }
            Path destination = target.resolve(relative);
            if (Files.isDirectory(entry)) {
                Files.createDirectories(destination);
                continue;
            }
            if (MARKER.equals(entry.getFileName().toString())
                    || VIEW_MARKER.equals(entry.getFileName().toString())) {
                continue;
            }
            Files.createDirectories(destination.getParent());
            Files.copy(entry, destination);
            makeWritable(destination);
        }
    }

    /**
     * Best-effort read-only hardening of one cache version.
     *
     * <p>Instance views are copies, so a hardening failure cannot create write-through. It does
     * leave the shared bytes writable by the current account, so the launcher surfaces the failure
     * count instead of pretending the cache is protected.</p>
     */
    private Harden hardenVersion(Path target) {
        List<Path> files;
        try (Stream<Path> walk = Files.walk(target)) {
            files = walk.filter(Files::isRegularFile)
                    .filter(path -> !Files.isSymbolicLink(path))
                    .toList();
        } catch (IOException error) {
            return new Harden(0, 1);
        }
        int readOnly = 0;
        int failures = 0;
        for (Path file : files) {
            if (makeReadOnly(file)) {
                readOnly++;
            } else {
                failures++;
            }
        }
        return new Harden(readOnly, failures);
    }

    private static boolean makeReadOnly(Path file) {
        try {
            DosFileAttributeView dos = Files.getFileAttributeView(file, DosFileAttributeView.class);
            if (dos != null) {
                dos.setReadOnly(true);
            } else {
                PosixFileAttributeView posix =
                        Files.getFileAttributeView(file, PosixFileAttributeView.class);
                if (posix == null) {
                    return false;
                }
                Set<PosixFilePermission> permissions =
                        EnumSet.copyOf(posix.readAttributes().permissions());
                permissions.removeAll(EnumSet.of(PosixFilePermission.OWNER_WRITE,
                        PosixFilePermission.GROUP_WRITE, PosixFilePermission.OTHERS_WRITE));
                posix.setPermissions(permissions);
            }
            return !Files.isWritable(file);
        } catch (IOException | RuntimeException error) {
            return false;
        }
    }

    private static void makeWritable(Path file) throws IOException {
        DosFileAttributeView dos = Files.getFileAttributeView(file, DosFileAttributeView.class);
        if (dos != null) {
            dos.setReadOnly(false);
        }
        PosixFileAttributeView posix = Files.getFileAttributeView(file, PosixFileAttributeView.class);
        if (posix != null) {
            Set<PosixFilePermission> permissions =
                    EnumSet.copyOf(posix.readAttributes().permissions());
            permissions.add(PosixFilePermission.OWNER_READ);
            permissions.add(PosixFilePermission.OWNER_WRITE);
            posix.setPermissions(permissions);
        }
        if (!Files.isWritable(file)) {
            throw new IOException("instance view file is not writable: " + file);
        }
    }

    private static String sourceFingerprint(Path source) {
        Path marker = source.resolve(MARKER);
        try {
            return Files.isRegularFile(marker) ? sha256(marker) : "";
        } catch (IOException error) {
            return "";
        }
    }

    private void quarantine(Path target, String kind, String version, String reason) throws IOException {
        Path quarantineRoot = root.resolve(kind).resolve(".quarantine");
        Files.createDirectories(quarantineRoot);
        Path destination = quarantineRoot.resolve(version + "-" + reason + "-" + Instant.now().toEpochMilli());
        atomicMove(target, destination);
    }

    private static void atomicMove(Path source, Path target) throws IOException {
        Files.createDirectories(target.getParent());
        try {
            Files.move(source, target, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException unavailable) {
            Files.move(source, target);
        }
    }

    private static void deleteTreeQuietly(Path root) {
        if (root == null || !Files.exists(root)) {
            return;
        }
        List<Path> paths;
        try (Stream<Path> walk = Files.walk(root)) {
            paths = walk.sorted((left, right) -> right.getNameCount() - left.getNameCount()).toList();
        } catch (IOException ignored) {
            return;
        }
        for (Path path : paths) {
            try {
                Files.deleteIfExists(path);
            } catch (IOException first) {
                if (clearReadOnly(path)) {
                    try {
                        Files.deleteIfExists(path);
                    } catch (IOException ignored) {
                        // A failed staging cleanup is quarantined by the next import attempt.
                    }
                }
            }
        }
    }

    private static boolean clearReadOnly(Path path) {
        try {
            DosFileAttributeView dos = Files.getFileAttributeView(path, DosFileAttributeView.class);
            if (dos != null) {
                dos.setReadOnly(false);
                return true;
            }
            PosixFileAttributeView posix =
                    Files.getFileAttributeView(path, PosixFileAttributeView.class);
            if (posix != null) {
                Set<PosixFilePermission> permissions =
                        EnumSet.copyOf(posix.readAttributes().permissions());
                permissions.add(PosixFilePermission.OWNER_WRITE);
                posix.setPermissions(permissions);
                return true;
            }
        } catch (IOException | RuntimeException ignored) {
            // The caller keeps the original failure.
        }
        return false;
    }

    private static void pruneEmpty(Path directory) {
        if (directory == null || !Files.isDirectory(directory)) {
            return;
        }
        try (Stream<Path> entries = Files.list(directory)) {
            if (entries.findAny().isEmpty()) {
                Files.deleteIfExists(directory);
            }
        } catch (IOException ignored) {
            // best effort
        }
    }

    private static String normalizeKind(String kind) {
        String value = kind == null ? "" : kind.trim().toLowerCase(Locale.ROOT);
        if (!KINDS.contains(value)) {
            throw new IllegalArgumentException("cache kind must be one of app,pgsql,node,mxc: " + kind);
        }
        return value;
    }

    private static String normalizeVersion(String version) {
        String value = version == null ? "" : version.trim();
        if (!value.matches("[A-Za-z0-9][A-Za-z0-9._+-]{0,127}")) {
            throw new IllegalArgumentException("unsafe cache version: " + version);
        }
        return value;
    }

    private static List<String> normalizeRequired(List<String> required) {
        LinkedHashSet<String> normalized = new LinkedHashSet<>();
        if (required != null) {
            for (String raw : required) {
                if (raw == null || raw.isBlank()) {
                    continue;
                }
                Path path = Path.of(raw).normalize();
                if (path.isAbsolute() || path.startsWith("..")) {
                    throw new IllegalArgumentException("required cache path must be relative: " + raw);
                }
                normalized.add(path.toString().replace('\\', '/'));
            }
        }
        return List.copyOf(normalized);
    }

    static String sha256(Path file) throws IOException {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException("SHA-256 unavailable", error);
        }
        try (InputStream input = Files.newInputStream(file)) {
            byte[] buffer = new byte[64 * 1024];
            int read;
            while ((read = input.read(buffer)) >= 0) {
                digest.update(buffer, 0, read);
            }
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    private static String jsonString(String json, String key) {
        if (json == null) {
            return null;
        }
        Matcher matcher = Pattern.compile("\"" + Pattern.quote(key)
                + "\"\\s*:\\s*\"((?:\\\\.|[^\"\\\\])*)\"").matcher(json);
        return matcher.find() ? unescapeJson(matcher.group(1)) : null;
    }

    private static String unescapeJson(String value) {
        StringBuilder out = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c != '\\' || i + 1 >= value.length()) {
                out.append(c);
                continue;
            }
            char next = value.charAt(++i);
            out.append(switch (next) {
                case '"' -> '"';
                case '\\' -> '\\';
                case '/' -> '/';
                case 'b' -> '\b';
                case 'f' -> '\f';
                case 'n' -> '\n';
                case 'r' -> '\r';
                case 't' -> '\t';
                default -> next;
            });
        }
        return out.toString();
    }

    private static String quote(String value) {
        return '"' + value.replace("\\", "\\\\").replace("\"", "\\\"") + '"';
    }

    record Result(Path path, boolean reused, Harden harden) {
    }

    record Harden(int readOnly, int failures) {
    }
}
