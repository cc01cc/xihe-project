package com.cc01cc.xihe.pkg;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

final class BackupArchive {

    static final String BACKUP_VERSION = "backup-v1";
    static final String MANIFEST_FILE = "manifest.json";
    static final int SCHEMA_VERSION = 1;
    private static final byte[] PG_DUMP_MAGIC = "PGDMP".getBytes(StandardCharsets.US_ASCII);

    private static final Set<String> ROOT_KEYS = Set.of(
            "backupVersion", "schemaVersion", "instanceId", "appVersion", "pgVersion",
            "nodeVersion", "mxcVersion", "dbSchemaVersion", "createdAt", "includesDatabase",
            "configPresent", "workspacesPresent", "storageRoots", "items");
    private static final Set<String> STORAGE_KEYS = Set.of(
            "rootId", "backupPath", "enabled", "present");
    private static final Set<String> ITEM_KEYS = Set.of(
            "path", "kind", "storageRootId", "sizeBytes", "sha256");
    private static final Set<String> KINDS = Set.of(
            "postgres-dump", "instance-manifest", "config", "workspace", "blob");
    private static final Pattern SHA256 = Pattern.compile("^[0-9a-f]{64}$");
    private static final Pattern ROOT_ID = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$");

    private BackupArchive() {
    }

    record StorageRoot(String rootId, Path path, boolean enabled) {
    }

    record Request(
            Path destination,
            Path instanceManifest,
            Path configDirectory,
            Path workspacesDirectory,
            List<StorageRoot> storageRoots,
            String instanceId,
            String appVersion,
            String pgVersion,
            String nodeVersion,
            String mxcVersion,
            String dbSchemaVersion) {
    }

    record Root(String rootId, String backupPath, boolean enabled, boolean present) {
    }

    record Entry(String path, String kind, String storageRootId, long sizeBytes, String sha256) {
    }

    record Verified(
            Path directory,
            String instanceId,
            String appVersion,
            String pgVersion,
            String nodeVersion,
            String mxcVersion,
            String dbSchemaVersion,
            String createdAt,
            boolean includesDatabase,
            boolean configPresent,
            boolean workspacesPresent,
            List<Root> roots,
            List<Entry> items) {

        Path dump() {
            return directory.resolve("db.dump");
        }
    }

    static Verified create(Request request) throws ArchiveException {
        Path destination = request.destination().toAbsolutePath().normalize();
        try {
            Files.createDirectories(destination);
            rejectUnexpectedEntries(destination);
            Files.copy(request.instanceManifest(), destination.resolve("instance.json"),
                    StandardCopyOption.REPLACE_EXISTING);
            boolean configPresent = copyDirectory(request.configDirectory(), destination.resolve("config"));
            boolean workspacesPresent = copyDirectory(
                    request.workspacesDirectory(), destination.resolve("data").resolve("workspaces"));
            List<Root> roots = new ArrayList<>();
            for (StorageRoot root : sortedRoots(request.storageRoots())) {
                String backupPath = backupPath(root.rootId());
                boolean present = false;
                if (root.enabled()) {
                    if (!Files.isDirectory(root.path())) {
                        throw failure("storage root 不可用：" + root.rootId() + "=" + root.path(),
                                "恢复该磁盘/目录后重试；离线 root 不会被静默跳过");
                    }
                    present = copyDirectory(root.path(), destination.resolve(backupPath));
                }
                roots.add(new Root(root.rootId(), backupPath, root.enabled(), present));
            }
            boolean includesDatabase = Files.isRegularFile(destination.resolve("db.dump"));
            writeManifest(destination, request, includesDatabase, configPresent, workspacesPresent, roots);
            return verify(destination, request.instanceId());
        } catch (ArchiveException error) {
            throw error;
        } catch (IOException error) {
            throw failure("创建备份失败：" + error.getMessage(),
                    "检查备份目录、storage root 与实例文件的可读性");
        }
    }

    static Verified verify(Path backupDirectory, String expectedInstanceId) throws ArchiveException {
        Path root = backupDirectory.toAbsolutePath().normalize();
        Path manifestPath = root.resolve(MANIFEST_FILE);
        if (!Files.isRegularFile(manifestPath)) {
            throw failure("备份目录缺少 manifest.json：" + root,
                    "使用 backup-v1 生成的备份目录");
        }
        try {
            Map<String, Object> json = InstanceJson.parse(Files.readString(manifestPath, StandardCharsets.UTF_8));
            exactKeys(json, ROOT_KEYS, "backup manifest");
            if (!BACKUP_VERSION.equals(InstanceJson.string(json, "backupVersion"))) {
                throw failure("不支持的备份格式：" + InstanceJson.string(json, "backupVersion"),
                        "只接受 backup-v1");
            }
            if (InstanceJson.integer(json, "schemaVersion") != SCHEMA_VERSION) {
                throw failure("不支持的备份 schemaVersion", "只接受 backup-v1/schemaVersion=1");
            }
            String instanceId = InstanceJson.string(json, "instanceId");
            if (!instanceId.equals(expectedInstanceId)) {
                throw failure("备份属于其他实例：" + instanceId + " != " + expectedInstanceId,
                        "不能跨实例恢复；请选择同一 instanceId 的空实例或停止实例");
            }
            String createdAt = InstanceJson.string(json, "createdAt");
            Instant.parse(createdAt);
            List<Root> roots = readRoots(json);
            List<Entry> items = readItems(json);
            boolean includesDatabase = InstanceJson.bool(json, "includesDatabase");
            boolean hasDump = items.stream().anyMatch(item -> "postgres-dump".equals(item.kind()));
            if (includesDatabase != hasDump) {
                throw failure("备份 manifest 的 includesDatabase 与 db.dump 不一致",
                        "备份已损坏；重新生成完整备份");
            }
            validateInstanceManifest(root, items, instanceId, json);
            validateItems(root, roots, items);
            validateCollections(root, roots, items, InstanceJson.bool(json, "configPresent"),
                    InstanceJson.bool(json, "workspacesPresent"));
            if (includesDatabase) {
                validateDatabaseDump(root.resolve("db.dump"));
            }
            return new Verified(root, instanceId,
                    InstanceJson.string(json, "appVersion"),
                    InstanceJson.string(json, "pgVersion"),
                    InstanceJson.string(json, "nodeVersion"),
                    InstanceJson.string(json, "mxcVersion"),
                    InstanceJson.string(json, "dbSchemaVersion"),
                    createdAt,
                    includesDatabase,
                    InstanceJson.bool(json, "configPresent"),
                    InstanceJson.bool(json, "workspacesPresent"),
                    List.copyOf(roots), List.copyOf(items));
        } catch (ArchiveException error) {
            throw error;
        } catch (DateTimeParseException error) {
            throw failure("备份 createdAt 不是 ISO-8601：" + error.getParsedString(),
                    "备份 manifest 已损坏");
        } catch (IOException error) {
            throw failure("读取备份 manifest 失败：" + error.getMessage(),
                    "确认备份目录完整且当前用户可读");
        } catch (IllegalArgumentException error) {
            throw failure("备份 manifest 不合法：" + error.getMessage(),
                    "使用 backup-v1 生成的 manifest，不要手工编辑");
        }
    }

    static void requireSameVersions(Verified backup, String appVersion, String pgVersion,
            String nodeVersion, String mxcVersion, String dbSchemaVersion) throws ArchiveException {
        requireSameVersion("app", appVersion, backup.appVersion());
        requireSameVersion("PostgreSQL", pgVersion, backup.pgVersion());
        requireSameVersion("Node", nodeVersion, backup.nodeVersion());
        requireSameVersion("MXC", mxcVersion, backup.mxcVersion());
        requireSameVersion("DB schema", dbSchemaVersion, backup.dbSchemaVersion());
    }

    static PreparedRestore prepareRestore(Verified backup, Path configDirectory,
            Path workspacesDirectory, List<StorageRoot> targetRoots) throws ArchiveException {
        try {
            Map<String, StorageRoot> roots = new HashMap<>();
            for (StorageRoot root : targetRoots) {
                roots.put(root.rootId(), root);
            }
            for (Root root : backup.roots()) {
                if (root.enabled() && !roots.containsKey(root.rootId())) {
                    throw failure("目标实例缺少 storage root：" + root.rootId(),
                            "先在目标 instance.json 中配置同 rootId 的本地目录");
                }
            }
            String stamp = Instant.now().toEpochMilli() + "-" + ProcessHandle.current().pid();
            List<Swap> swaps = new ArrayList<>();
            swaps.add(stageCollection(backup, "config", "", backup.configPresent(),
                    backup.directory().resolve("config"), configDirectory, swaps.size(), stamp));
            swaps.add(stageCollection(backup, "workspace", "", backup.workspacesPresent(),
                    backup.directory().resolve("data").resolve("workspaces"),
                    workspacesDirectory, swaps.size(), stamp));
            for (Root root : backup.roots()) {
                StorageRoot target = roots.get(root.rootId());
                if (root.enabled() && target != null) {
                    if (!target.enabled()) {
                        throw failure("目标 storage root 已禁用：" + root.rootId(),
                                "启用目标 root 后重试；恢复不会写入禁用目录");
                    }
                    swaps.add(stageCollection(backup, "blob", root.rootId(), root.present(),
                            backup.directory().resolve(root.backupPath()), target.path(),
                            swaps.size(), stamp));
                }
            }
            return new PreparedRestore(swaps);
        } catch (ArchiveException error) {
            throw error;
        } catch (IOException error) {
            throw failure("准备恢复文件失败：" + error.getMessage(),
                    "检查目标 dataRoot、storage root 的写权限和磁盘空间");
        }
    }

    static void prune(Path backupRoot, String instanceId, int keep) throws ArchiveException {
        if (keep < 1 || !Files.isDirectory(backupRoot)) {
            return;
        }
        try {
            List<RetentionCandidate> candidates = new ArrayList<>();
            try (var children = Files.list(backupRoot)) {
                for (Path child : children.filter(Files::isDirectory).toList()) {
                    if (!Files.isRegularFile(child.resolve(MANIFEST_FILE))) {
                        continue;
                    }
                    RetentionCandidate candidate = retentionCandidate(child, instanceId);
                    if (candidate != null) {
                        candidates.add(candidate);
                    } else {
                        // An incomplete/corrupt directory is not a valid retention candidate.
                    }
                }
            }
            candidates.sort(Comparator.comparing(RetentionCandidate::createdAt).reversed());
            if (candidates.size() <= keep) {
                return;
            }
            Path trash = backupRoot.resolve(".trash");
            Files.createDirectories(trash);
            for (RetentionCandidate expired : candidates.subList(keep, candidates.size())) {
                Path target = trash.resolve(expired.path().getFileName() + "-" + Instant.now().toEpochMilli());
                Files.move(expired.path(), target);
            }
        } catch (IOException error) {
            throw failure("备份保留策略执行失败：" + error.getMessage(),
                    "检查备份目录写权限；已完成的新备份仍然有效");
        }
    }

    static String portable(Path path) {
        return path.toString().replace('\\', '/');
    }

    private static void validateInstanceManifest(Path root, List<Entry> items, String instanceId,
            Map<String, Object> manifest) throws ArchiveException {
        Entry entry = items.stream()
                .filter(item -> "instance-manifest".equals(item.kind()))
                .findFirst()
                .orElseThrow(() -> failure("备份缺少 instance.json", "重新生成 backup-v1"));
        try {
            Map<String, Object> instance = InstanceJson.parse(
                    Files.readString(root.resolve(entry.path()), StandardCharsets.UTF_8));
            InstanceSchema.validate(instance);
            if (!instanceId.equals(InstanceJson.string(instance, "instanceId"))) {
                throw failure("备份 manifest 与 instance.json 的 instanceId 不一致",
                        "备份已损坏");
            }
            Map<String, Object> versions = InstanceJson.object(instance, "versions");
            compareManifestVersion("appVersion", "app", versions, manifest);
            compareManifestVersion("pgVersion", "pg", versions, manifest);
            compareManifestVersion("nodeVersion", "node", versions, manifest);
            compareManifestVersion("mxcVersion", "mxc", versions, manifest);
        } catch (ArchiveException error) {
            throw error;
        } catch (IOException | IllegalArgumentException error) {
            throw failure("备份 instance.json 不合法：" + error.getMessage(),
                    "备份已损坏；不要手工编辑备份文件");
        }
    }

    private static void compareManifestVersion(String field, String instanceKey,
            Map<String, Object> instanceVersions, Map<String, Object> manifest)
            throws ArchiveException {
        if (!InstanceJson.string(manifest, field).equals(InstanceJson.string(instanceVersions, instanceKey))) {
            throw failure("备份 manifest 与 instance.json 的 " + field + " 不一致",
                    "备份已损坏");
        }
    }

    private static void validateItems(Path root, List<Root> roots, List<Entry> items)
            throws ArchiveException {
        Map<String, Root> rootById = new HashMap<>();
        for (Root storage : roots) {
            rootById.put(storage.rootId(), storage);
            if (!storage.enabled() && storage.present()) {
                throw failure("禁用的 storage root 不能声明 present=true：" + storage.rootId(),
                        "备份 manifest 已损坏");
            }
        }
        Set<String> paths = new HashSet<>();
        try {
            Path realRoot = root.toRealPath();
            for (Entry item : items) {
                if (!paths.add(item.path())) {
                    throw failure("备份 item 重复：" + item.path(), "备份 manifest 已损坏");
                }
                Path file = root.resolve(item.path()).normalize();
                if (!file.startsWith(root) || !Files.isRegularFile(file)) {
                    throw failure("备份 item 缺失或越界：" + item.path(), "备份目录不完整");
                }
                Path real = file.toRealPath();
                if (!real.startsWith(realRoot)) {
                    throw failure("备份 item 指向备份目录之外：" + item.path(), "拒绝符号链接逃逸");
                }
                if (Files.size(file) != item.sizeBytes()
                        || !RuntimeCache.sha256(file).equals(item.sha256())) {
                    throw failure("备份 item SHA-256 不符：" + item.path(),
                            "重新生成备份；不要使用损坏的归档");
                }
                if ("blob".equals(item.kind())) {
                    Root storage = rootById.get(item.storageRootId());
                    if (storage == null || !item.path().startsWith(storage.backupPath() + "/")) {
                        throw failure("blob item 指向未知或不匹配的 storage root：" + item.storageRootId(),
                                "备份 manifest 已损坏");
                    }
                }
                validateItemShape(item);
            }
        } catch (ArchiveException error) {
            throw error;
        } catch (IOException error) {
            throw failure("校验备份文件失败：" + error.getMessage(), "备份目录不可读");
        }
    }

    private static void validateCollections(Path root, List<Root> roots, List<Entry> items,
            boolean configPresent, boolean workspacesPresent) throws ArchiveException {
        boolean configItems = items.stream().anyMatch(item -> "config".equals(item.kind()));
        boolean workspaceItems = items.stream().anyMatch(item -> "workspace".equals(item.kind()));
        if (configItems && !configPresent) {
            throw failure("备份 configPresent=false 但包含 config 文件：" + root,
                    "备份 manifest 已损坏");
        }
        if (workspaceItems && !workspacesPresent) {
            throw failure("备份 workspacesPresent=false 但包含 workspace 文件：" + root,
                    "备份 manifest 已损坏");
        }
        for (Root storage : roots) {
            boolean hasFiles = items.stream().anyMatch(item -> "blob".equals(item.kind())
                    && storage.rootId().equals(item.storageRootId()));
            if (hasFiles && !storage.present()) {
                throw failure("storage root present=false 但包含文件：" + storage.rootId(),
                        "备份 manifest 已损坏");
            }
        }
    }

    /**
     * A manifest hash only proves the bytes did not change after the manifest was written. It does
     * not prove the bytes are a PostgreSQL custom archive: an empty/truncated pg_dump output, or a
     * hand-edited manifest over arbitrary bytes, would otherwise pass verification and fail only
     * after a restore had already started. The custom archive format starts with the ASCII magic
     * "PGDMP"; reject anything else before the target instance is touched.
     */
    private static void validateDatabaseDump(Path dump) throws ArchiveException {
        try (InputStream input = Files.newInputStream(dump)) {
            byte[] actual = input.readNBytes(PG_DUMP_MAGIC.length);
            if (!java.util.Arrays.equals(actual, PG_DUMP_MAGIC)) {
                throw failure("db.dump 不是 PostgreSQL custom-format archive:" + dump,
                        "重新生成完整备份；不要手工替换 db.dump");
            }
        } catch (ArchiveException error) {
            throw error;
        } catch (IOException error) {
            throw failure("读取 db.dump 失败：" + error.getMessage(),
                    "备份目录不完整或当前用户不可读");
        }
    }

    private static void validateItemShape(Entry item) throws ArchiveException {
        switch (item.kind()) {
            case "postgres-dump" -> requirePath(item, "db.dump");
            case "instance-manifest" -> requirePath(item, "instance.json");
            case "config" -> requirePrefix(item, "config/");
            case "workspace" -> requirePrefix(item, "data/workspaces/");
            case "blob" -> {
                if (item.storageRootId().isBlank()) {
                    throw failure("blob item 缺少 storageRootId：" + item.path(), "备份 manifest 已损坏");
                }
            }
            default -> throw failure("未知备份 item kind：" + item.kind(), "备份 manifest 已损坏");
        }
    }

    private static void requirePath(Entry item, String expected) throws ArchiveException {
        if (!expected.equals(item.path())) {
            throw failure("备份 item 路径不符合 " + item.kind() + "：" + item.path(),
                    "备份 manifest 已损坏");
        }
    }

    private static void requirePrefix(Entry item, String prefix) throws ArchiveException {
        if (!item.path().startsWith(prefix) || item.path().length() == prefix.length()) {
            throw failure("备份 item 路径不符合 " + item.kind() + "：" + item.path(),
                    "备份 manifest 已损坏");
        }
    }

    private static List<Root> readRoots(Map<String, Object> json) {
        List<Root> roots = new ArrayList<>();
        Set<String> ids = new HashSet<>();
        for (Object raw : InstanceJson.array(json, "storageRoots")) {
            if (!(raw instanceof Map<?, ?> map)) {
                throw new IllegalArgumentException("storageRoots items must be objects");
            }
            @SuppressWarnings("unchecked")
            Map<String, Object> root = (Map<String, Object>) map;
            exactKeys(root, STORAGE_KEYS, "storageRoots[]");
            Root value = new Root(
                    InstanceJson.string(root, "rootId"),
                    InstanceJson.string(root, "backupPath"),
                    InstanceJson.bool(root, "enabled"),
                    InstanceJson.bool(root, "present"));
            if (!ROOT_ID.matcher(value.rootId()).matches()) {
                throw new IllegalArgumentException("invalid storage rootId " + value.rootId());
            }
            if (!ids.add(value.rootId())) {
                throw new IllegalArgumentException("duplicate storage root " + value.rootId());
            }
            if (!value.backupPath().equals(backupPath(value.rootId()))) {
                throw new IllegalArgumentException("invalid storage backupPath for " + value.rootId());
            }
            roots.add(value);
        }
        if (!ids.contains("default")) {
            throw new IllegalArgumentException("storageRoots must contain default");
        }
        return roots;
    }

    private static List<Entry> readItems(Map<String, Object> json) {
        List<Entry> items = new ArrayList<>();
        for (Object raw : InstanceJson.array(json, "items")) {
            if (!(raw instanceof Map<?, ?> map)) {
                throw new IllegalArgumentException("items must be objects");
            }
            @SuppressWarnings("unchecked")
            Map<String, Object> item = (Map<String, Object>) map;
            exactKeys(item, ITEM_KEYS, "items[]");
            long size = InstanceJson.integer(item, "sizeBytes");
            String sha256 = InstanceJson.string(item, "sha256");
            String kind = InstanceJson.string(item, "kind");
            if (size < 0 || !SHA256.matcher(sha256).matches() || !KINDS.contains(kind)) {
                throw new IllegalArgumentException("invalid item " + InstanceJson.string(item, "path"));
            }
            items.add(new Entry(
                    InstanceJson.string(item, "path"),
                    kind,
                    InstanceJson.string(item, "storageRootId"),
                    size,
                    sha256));
            validateRelativePath(items.get(items.size() - 1).path());
        }
        if (items.isEmpty()) {
            throw new IllegalArgumentException("backup has no items");
        }
        return items;
    }

    private static void validateRelativePath(String path) {
        if (path.isBlank() || path.startsWith("/") || path.contains("\\") || path.contains("\0")) {
            throw new IllegalArgumentException("invalid backup path " + path);
        }
        for (String segment : path.split("/")) {
            if (segment.isEmpty() || ".".equals(segment) || "..".equals(segment)) {
                throw new IllegalArgumentException("invalid backup path " + path);
            }
        }
    }

    private static Swap stageCollection(Verified backup, String kind, String storageRootId,
            boolean present, Path source, Path target, int index, String stamp)
            throws IOException, ArchiveException {
        Path normalizedTarget = target.toAbsolutePath().normalize();
        Path stage = normalizedTarget.resolveSibling(
                normalizedTarget.getFileName() + ".restore-new-" + stamp + "-" + index);
        deleteOwnedTree(stage);
        Files.createDirectories(stage);
        if (present) {
            for (Entry item : backup.items()) {
                if (!kind.equals(item.kind())
                        || ("blob".equals(kind) && !storageRootId.equals(item.storageRootId()))) {
                    continue;
                }
                Path relative = relativeItemPath(item, backup.roots());
                Path destination = stage.resolve(relative);
                Files.createDirectories(destination.getParent());
                Files.copy(source.resolve(relative), destination, StandardCopyOption.REPLACE_EXISTING);
                if (!RuntimeCache.sha256(destination).equals(item.sha256())) {
                    deleteOwnedTree(stage);
                    throw failure("恢复暂存文件 SHA-256 不符：" + item.path(), "检查目标磁盘");
                }
            }
        }
        return new Swap(stage, normalizedTarget, kind);
    }

    private static Path relativeItemPath(Entry item, List<Root> roots) {
        for (Root root : roots) {
            String prefix = root.backupPath() + "/";
            if ("blob".equals(item.kind()) && root.rootId().equals(item.storageRootId())
                    && item.path().startsWith(prefix)) {
                return Path.of(item.path().substring(prefix.length()));
            }
        }
        return switch (item.kind()) {
            case "config" -> Path.of(item.path().substring("config/".length()));
            case "workspace" -> Path.of(item.path().substring("data/workspaces/".length()));
            default -> Path.of(item.path());
        };
    }

    private static boolean copyDirectory(Path source, Path destination) throws IOException, ArchiveException {
        if (!Files.isDirectory(source)) {
            return false;
        }
        Files.createDirectories(destination);
        try (var walk = Files.walk(source)) {
            for (Path entry : walk.sorted().toList()) {
                Path relative = source.relativize(entry);
                Path target = destination.resolve(relative);
                if (Files.isSymbolicLink(entry)) {
                    throw failure("备份拒绝符号链接：" + entry, "移除链接后重试");
                }
                if (Files.isDirectory(entry)) {
                    Files.createDirectories(target);
                } else if (Files.isRegularFile(entry)) {
                    Files.createDirectories(target.getParent());
                    Files.copy(entry, target, StandardCopyOption.REPLACE_EXISTING);
                }
            }
        }
        return true;
    }

    private static List<StorageRoot> sortedRoots(List<StorageRoot> roots) {
        List<StorageRoot> sorted = new ArrayList<>(roots);
        sorted.sort(Comparator.comparing(StorageRoot::rootId));
        return sorted;
    }

    private static String backupPath(String rootId) {
        return "default".equals(rootId) ? "data/blobs" : "data/storage-roots/" + rootId;
    }

    private static void rejectUnexpectedEntries(Path destination) throws IOException, ArchiveException {
        try (var entries = Files.list(destination)) {
            List<Path> existing = entries.toList();
            if (existing.stream().anyMatch(path -> !"db.dump".equals(path.getFileName().toString()))) {
                throw failure("备份目录非空：" + destination, "选择新的空目录；不会覆盖已有备份");
            }
        }
    }

    private static void writeManifest(Path destination, Request request, boolean includesDatabase,
            boolean configPresent, boolean workspacesPresent, List<Root> roots)
            throws IOException, ArchiveException {
        List<Entry> items = new ArrayList<>();
        collectItem(destination, destination.resolve("instance.json"), "instance-manifest", "", items);
        if (includesDatabase) {
            collectItem(destination, destination.resolve("db.dump"), "postgres-dump", "", items);
        }
        collectTree(destination, destination.resolve("config"), "config", "", items);
        collectTree(destination, destination.resolve("data").resolve("workspaces"),
                "workspace", "", items);
        for (Root root : roots) {
            collectTree(destination, destination.resolve(root.backupPath()), "blob", root.rootId(), items);
        }
        items.sort(Comparator.comparing(Entry::path));
        StringBuilder json = new StringBuilder();
        json.append("{\n");
        json.append("  \"backupVersion\": ").append(InstanceJson.quote(BACKUP_VERSION)).append(",\n");
        json.append("  \"schemaVersion\": ").append(SCHEMA_VERSION).append(",\n");
        json.append("  \"instanceId\": ").append(InstanceJson.quote(request.instanceId())).append(",\n");
        json.append("  \"appVersion\": ").append(InstanceJson.quote(request.appVersion())).append(",\n");
        json.append("  \"pgVersion\": ").append(InstanceJson.quote(request.pgVersion())).append(",\n");
        json.append("  \"nodeVersion\": ").append(InstanceJson.quote(request.nodeVersion())).append(",\n");
        json.append("  \"mxcVersion\": ").append(InstanceJson.quote(request.mxcVersion())).append(",\n");
        json.append("  \"dbSchemaVersion\": ").append(InstanceJson.quote(request.dbSchemaVersion())).append(",\n");
        json.append("  \"createdAt\": ").append(InstanceJson.quote(Instant.now().toString())).append(",\n");
        json.append("  \"includesDatabase\": ").append(includesDatabase).append(",\n");
        json.append("  \"configPresent\": ").append(configPresent).append(",\n");
        json.append("  \"workspacesPresent\": ").append(workspacesPresent).append(",\n");
        json.append("  \"storageRoots\": [\n");
        List<String> rootEntries = new ArrayList<>();
        for (Root root : roots) {
            rootEntries.add("    {"
                    + "\"rootId\": " + InstanceJson.quote(root.rootId()) + ", "
                    + "\"backupPath\": " + InstanceJson.quote(root.backupPath()) + ", "
                    + "\"enabled\": " + root.enabled() + ", "
                    + "\"present\": " + root.present() + "}");
        }
        json.append(String.join(",\n", rootEntries)).append("\n  ],\n");
        json.append("  \"items\": [\n");
        List<String> itemEntries = new ArrayList<>();
        for (Entry item : items) {
            itemEntries.add("    {"
                    + "\"path\": " + InstanceJson.quote(item.path()) + ", "
                    + "\"kind\": " + InstanceJson.quote(item.kind()) + ", "
                    + "\"storageRootId\": " + InstanceJson.quote(item.storageRootId()) + ", "
                    + "\"sizeBytes\": " + item.sizeBytes() + ", "
                    + "\"sha256\": " + InstanceJson.quote(item.sha256()) + "}");
        }
        json.append(String.join(",\n", itemEntries)).append("\n  ]\n}\n");
        atomicWrite(destination.resolve(MANIFEST_FILE), json.toString());
    }

    private static void collectTree(Path root, Path source, String kind, String storageRootId,
            List<Entry> items) throws IOException, ArchiveException {
        if (!Files.isDirectory(source)) {
            return;
        }
        try (var walk = Files.walk(source)) {
            for (Path file : walk.filter(Files::isRegularFile).sorted().toList()) {
                if (Files.isSymbolicLink(file)) {
                    throw failure("备份拒绝符号链接：" + file, "移除链接后重试");
                }
                collectItem(root, file, kind, storageRootId, items);
            }
        }
    }

    private static void collectItem(Path root, Path file, String kind, String storageRootId,
            List<Entry> items) throws IOException {
        items.add(new Entry(portable(root.relativize(file)), kind, storageRootId,
                Files.size(file), RuntimeCache.sha256(file)));
    }

    private static void atomicWrite(Path file, String content) throws IOException {
        Path tmp = file.resolveSibling(file.getFileName() + ".tmp-" + ProcessHandle.current().pid());
        Files.writeString(tmp, content, StandardCharsets.UTF_8);
        try {
            Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (java.nio.file.AtomicMoveNotSupportedException unavailable) {
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static RetentionCandidate retentionCandidate(Path directory, String instanceId) {
        try {
            Map<String, Object> json = InstanceJson.parse(
                    Files.readString(directory.resolve(MANIFEST_FILE), StandardCharsets.UTF_8));
            if (!BACKUP_VERSION.equals(InstanceJson.string(json, "backupVersion"))
                    || !instanceId.equals(InstanceJson.string(json, "instanceId"))) {
                return null;
            }
            return new RetentionCandidate(directory, Instant.parse(InstanceJson.string(json, "createdAt")));
        } catch (IOException | RuntimeException error) {
            return null;
        }
    }

    private static void requireSameVersion(String label, String current, String backup)
            throws ArchiveException {
        if ("app".equals(label)
                && (isUnknownVersion(current) || isUnknownVersion(backup))) {
            throw failure("restore app 版本未知：当前 " + displayVersion(current)
                            + "，备份 " + displayVersion(backup),
                    "拒绝在 app 版本未知时恢复；先用 --app-version 固化当前实例版本");
        }
        if (backup == null || backup.isBlank() || current == null || current.isBlank()
                || isUnknownVersion(current) || isUnknownVersion(backup)) {
            return;
        }
        if (!current.equalsIgnoreCase(backup)) {
            throw failure("restore " + label + " 版本不一致：当前 " + current + "，备份 " + backup,
                    "恢复到同版本实例；先按备份版本切换 manifest");
        }
    }

    private static boolean isUnknownVersion(String value) {
        return value == null || value.isBlank() || "unknown".equalsIgnoreCase(value.trim());
    }

    private static String displayVersion(String value) {
        return isUnknownVersion(value) ? "unknown" : value.trim();
    }

    private static void exactKeys(Map<String, Object> object, Set<String> keys, String label) {
        for (String key : object.keySet()) {
            if (!keys.contains(key)) {
                throw new IllegalArgumentException(label + " unknown key " + key);
            }
        }
        for (String key : keys) {
            if (!object.containsKey(key)) {
                throw new IllegalArgumentException(label + " missing key " + key);
            }
        }
    }

    private static void deleteOwnedTree(Path root) throws IOException {
        if (!Files.exists(root)) {
            return;
        }
        try (var walk = Files.walk(root)) {
            for (Path path : walk.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(path);
            }
        }
    }

    static ArchiveException failure(String message, String action) {
        return new ArchiveException(message, action);
    }

    static final class ArchiveException extends Exception {
        private final String action;

        ArchiveException(String message, String action) {
            super(message);
            this.action = action;
        }

        String action() {
            return action;
        }
    }

    static final class PreparedRestore {
        private final List<Swap> swaps;

        private PreparedRestore(List<Swap> swaps) {
            this.swaps = swaps;
        }

        List<Path> commit() throws ArchiveException {
            List<Swap> completed = new ArrayList<>();
            try {
                for (Swap swap : swaps) {
                    Files.createDirectories(swap.target().getParent());
                    Path old = null;
                    try {
                        if (Files.exists(swap.target())) {
                            old = swap.target().resolveSibling(
                                    swap.target().getFileName() + ".restore-old-"
                                            + Instant.now().toEpochMilli());
                            Files.move(swap.target(), old);
                        }
                        Files.move(swap.stage(), swap.target());
                    } catch (IOException error) {
                        if (old != null && Files.exists(old) && !Files.exists(swap.target())) {
                            Files.move(old, swap.target());
                        }
                        throw error;
                    }
                    completed.add(new Swap(swap.stage(), swap.target(), swap.kind(), old));
                }
                return completed.stream().map(Swap::old).filter(java.util.Objects::nonNull).toList();
            } catch (IOException error) {
                rollback(completed);
                throw failure("提交恢复文件失败：" + error.getMessage(),
                        "检查目标盘符和权限；旧目录保留在 *.restore-old-*");
            }
        }

        void abort() {
            for (Swap swap : swaps) {
                try {
                    deleteOwnedTree(swap.stage());
                } catch (IOException ignored) {
                    // Best-effort cleanup of a directory created by this process only.
                }
            }
        }

        private void rollback(List<Swap> completed) {
            for (Swap swap : completed.reversed()) {
                try {
                    deleteOwnedTree(swap.target());
                    if (swap.old() != null) {
                        Files.move(swap.old(), swap.target());
                    }
                } catch (IOException ignored) {
                    // The original old directory remains recoverable even if rollback is partial.
                }
            }
        }
    }

    private record Swap(Path stage, Path target, String kind, Path old) {
        private Swap(Path stage, Path target, String kind) {
            this(stage, target, kind, null);
        }
    }

    private record RetentionCandidate(Path path, Instant createdAt) {
    }
}
