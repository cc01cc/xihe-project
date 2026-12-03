package com.cc01cc.p.xihe.cp.files;

/** Result of an immutable blob write. */
public record StoredBlob(
        String sha256,
        long sizeBytes,
        String storageRootId,
        String storageKey) {

    public StoredBlob {
        if (sha256 == null || sha256.length() != 64 || storageRootId == null
                || storageKey == null || sizeBytes < 0) {
            throw new IllegalArgumentException("Invalid stored blob metadata");
        }
    }

    public StoredBlob(String sha256, long sizeBytes, String storageKey) {
        this(sha256, sizeBytes, BlobStorageRoot.DEFAULT_ROOT_ID, storageKey);
    }
}
