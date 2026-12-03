package com.cc01cc.p.xihe.cp.files;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/** Registry of local blob roots belonging to one XH instance. */
public final class BlobStoreRegistry {

    private final Map<String, BlobStorageRoot> roots;
    private final Map<String, BlobStore> stores;

    public BlobStoreRegistry(List<BlobStorageRoot> configuredRoots) {
        if (configuredRoots == null || configuredRoots.isEmpty()) {
            throw new FileStorageException(
                    FileStorageException.Code.STORAGE_ROOT_CONFIG_INVALID,
                    "At least one blob storage root is required");
        }
        Map<String, BlobStorageRoot> byId = new LinkedHashMap<>();
        for (BlobStorageRoot root : configuredRoots) {
            if (byId.putIfAbsent(root.rootId(), root) != null) {
                throw new FileStorageException(
                        FileStorageException.Code.STORAGE_ROOT_CONFIG_INVALID,
                        "Blob storage root ids must be unique");
            }
        }
        BlobStorageRoot defaultRoot = byId.get(BlobStorageRoot.DEFAULT_ROOT_ID);
        if (defaultRoot == null || !defaultRoot.enabled()) {
            throw new FileStorageException(
                    FileStorageException.Code.STORAGE_ROOT_CONFIG_INVALID,
                    "An enabled default blob storage root is required");
        }
        rejectOverlappingRoots(byId.values());
        this.roots = new LinkedHashMap<>(byId);
        Map<String, BlobStore> opened = new LinkedHashMap<>();
        opened.put(defaultRoot.rootId(), new LocalBlobStore(
                defaultRoot.rootId(), defaultRoot.path(), defaultRoot.quotaBytes()));
        this.stores = new LinkedHashMap<>(opened);
    }

    public synchronized List<BlobStorageRoot> roots() {
        List<BlobStorageRoot> result = new ArrayList<>(roots.values());
        result.sort(Comparator.comparing(BlobStorageRoot::rootId));
        return List.copyOf(result);
    }

    public synchronized Optional<BlobStorageRoot> root(String rootId) {
        return Optional.ofNullable(roots.get(rootId));
    }

    public synchronized Optional<BlobStore> findStore(String rootId) {
        ensureOpened(roots.get(rootId));
        return Optional.ofNullable(stores.get(rootId));
    }

    public synchronized BlobStore requireAvailableStore(String rootId) {
        ensureOpened(roots.get(rootId));
        BlobStore store = stores.get(rootId);
        if (store == null || !store.available()) {
            throw new FileStorageException(
                    FileStorageException.Code.BLOB_ROOT_UNAVAILABLE,
                    "Blob storage root is unavailable");
        }
        return store;
    }

    public synchronized boolean isAvailable(String rootId) {
        ensureOpened(roots.get(rootId));
        BlobStore store = stores.get(rootId);
        return store != null && store.available();
    }

    public synchronized long remainingCapacityBytes(String rootId) {
        ensureOpened(roots.get(rootId));
        BlobStore store = stores.get(rootId);
        return store == null || !store.available() ? 0 : store.remainingCapacityBytes();
    }

    public synchronized List<String> availableRootIds() {
        return roots.values().stream()
                .filter(BlobStorageRoot::enabled)
                .map(BlobStorageRoot::rootId)
                .filter(this::isAvailable)
                .sorted()
                .toList();
    }

    public synchronized void removeRoot(String rootId) {
        if (BlobStorageRoot.DEFAULT_ROOT_ID.equals(rootId)) {
            throw new FileStorageException(
                    FileStorageException.Code.STORAGE_ROOT_CONFIG_INVALID,
                    "The default blob storage root cannot be removed");
        }
        if (!roots.containsKey(rootId)) {
            throw new FileStorageException(
                    FileStorageException.Code.STORAGE_ROOT_CONFIG_INVALID,
                    "Blob storage root is not configured");
        }
        Map<String, BlobStorageRoot> remainingRoots = new LinkedHashMap<>(roots);
        remainingRoots.remove(rootId);
        Map<String, BlobStore> remainingStores = new LinkedHashMap<>(stores);
        remainingStores.remove(rootId);
        roots.clear();
        roots.putAll(remainingRoots);
        stores.clear();
        stores.putAll(remainingStores);
    }

    private void ensureOpened(BlobStorageRoot root) {
        if (root == null || !root.enabled() || stores.containsKey(root.rootId())) {
            return;
        }
        if (!Files.exists(root.path(), LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        try {
            stores.put(root.rootId(), new LocalBlobStore(
                    root.rootId(), root.path(), root.quotaBytes(), false));
        } catch (BlobStoreException | SecurityException e) {
            // An unavailable extra root must not make the whole instance fail to start.
            return;
        }
    }

    private static void rejectOverlappingRoots(Iterable<BlobStorageRoot> candidates) {
        List<String> paths = new ArrayList<>();
        for (BlobStorageRoot root : candidates) {
            String candidate = normalized(realOrConfigured(root.path()));
            for (String existing : paths) {
                if (contained(candidate, existing) || contained(existing, candidate)) {
                    throw new FileStorageException(
                            FileStorageException.Code.STORAGE_ROOT_CONFIG_INVALID,
                            "Blob storage roots must not overlap");
                }
            }
            paths.add(candidate);
        }
    }

    private static Path realOrConfigured(Path path) {
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
            return path.toAbsolutePath().normalize();
        }
        try {
            return path.toRealPath();
        } catch (IOException e) {
            throw new FileStorageException(
                    FileStorageException.Code.STORAGE_ROOT_CONFIG_INVALID,
                    "Blob storage root could not be resolved", e);
        }
    }

    private static String normalized(Path path) {
        return path.toAbsolutePath().normalize().toString()
                .replace('\\', '/')
                .toLowerCase(Locale.ROOT);
    }

    private static boolean contained(String candidate, String base) {
        return candidate.equals(base) || candidate.startsWith(base + "/");
    }
}
