package com.cc01cc.p.xihe.cp.files;

import java.util.Comparator;
import java.util.List;

/** Chooses a physical local root for one logical file write. */
public final class FileStorageRouter {

    private final BlobStoreRegistry registry;

    public FileStorageRouter(BlobStoreRegistry registry) {
        if (registry == null) {
            throw new IllegalArgumentException("Blob store registry is required");
        }
        this.registry = registry;
    }

    public BlobStore selectForWrite(long requiredBytes) {
        if (requiredBytes < 0) {
            throw new IllegalArgumentException("Required blob capacity cannot be negative");
        }
        List<BlobStorageRoot> candidates = registry.roots().stream()
                .filter(BlobStorageRoot::enabled)
                .sorted(writeOrder())
                .toList();
        for (BlobStorageRoot candidate : candidates) {
            if (capacityFits(candidate.rootId(), requiredBytes)) {
                return registry.requireAvailableStore(candidate.rootId());
            }
        }
        throw new FileStorageException(
                FileStorageException.Code.FILE_STORAGE_CAPACITY_EXCEEDED,
                "No blob storage root has enough capacity");
    }

    public BlobStore requireTarget(String rootId, long requiredBytes) {
        BlobStorageRoot root = registry.root(rootId)
                .orElseThrow(() -> new FileStorageException(
                        FileStorageException.Code.BLOB_ROOT_UNAVAILABLE,
                        "Blob storage root is unavailable"));
        if (!root.enabled() || !registry.isAvailable(rootId)) {
            throw new FileStorageException(
                    FileStorageException.Code.BLOB_ROOT_UNAVAILABLE,
                    "Blob storage root is unavailable");
        }
        if (!capacityFits(rootId, requiredBytes)) {
            throw new FileStorageException(
                    FileStorageException.Code.FILE_STORAGE_CAPACITY_EXCEEDED,
                    "Blob storage root has insufficient capacity");
        }
        return registry.requireAvailableStore(rootId);
    }

    public BlobStore requireRead(String rootId) {
        return registry.requireAvailableStore(rootId);
    }

    public boolean isAvailable(String rootId) {
        return registry.isAvailable(rootId);
    }

    public List<String> availableRootIds() {
        return registry.availableRootIds();
    }

    private boolean capacityFits(String rootId, long requiredBytes) {
        return registry.isAvailable(rootId)
                && registry.remainingCapacityBytes(rootId) >= requiredBytes;
    }

    private static Comparator<BlobStorageRoot> writeOrder() {
        return Comparator
                .comparing((BlobStorageRoot root) ->
                        !BlobStorageRoot.DEFAULT_ROOT_ID.equals(root.rootId()))
                .thenComparing(Comparator.comparingInt(BlobStorageRoot::priority).reversed())
                .thenComparing(BlobStorageRoot::rootId);
    }
}
