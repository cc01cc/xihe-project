package com.cc01cc.p.xihe.cp.files;

import java.nio.file.Path;
import java.util.regex.Pattern;

/** Immutable local storage-root configuration for one XH instance. */
public record BlobStorageRoot(
        String rootId,
        String kind,
        Path path,
        long quotaBytes,
        int priority,
        boolean enabled) {

    public static final String DEFAULT_ROOT_ID = "default";
    private static final String LOCAL_KIND = "local";
    private static final Pattern ROOT_ID =
            Pattern.compile("^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$");

    public BlobStorageRoot {
        if (rootId == null || !ROOT_ID.matcher(rootId).matches()) {
            throw new IllegalArgumentException("Blob storage root id is invalid");
        }
        if (!LOCAL_KIND.equals(kind)) {
            throw new IllegalArgumentException("Only local blob storage roots are supported");
        }
        if (path == null || !path.isAbsolute()) {
            throw new IllegalArgumentException("Blob storage root path must be absolute");
        }
        if (quotaBytes <= 0) {
            throw new IllegalArgumentException("Blob storage root quota must be positive");
        }
        path = path.normalize();
    }

    public static BlobStorageRoot defaultRoot(Path path, long quotaBytes) {
        return new BlobStorageRoot(DEFAULT_ROOT_ID, LOCAL_KIND, path, quotaBytes, 0, true);
    }
}
