package com.cc01cc.p.xihe.cp.harness;

import java.io.InputStream;
import java.util.UUID;

/** CP-owned sink for imported attachment bytes. */
public interface HarnessAttachmentMaterializer {

    UUID materialize(
            UUID workspaceId,
            UUID ownerUserId,
            String filename,
            String mimeType,
            long sizeBytes,
            InputStream content);

    /** Discards a logical file that is no longer referenced by an imported event. */
    default void discard(UUID workspaceId, UUID ownerUserId, UUID fileId) {
        // Test materializers have no backing store to clean up.
    }
}
