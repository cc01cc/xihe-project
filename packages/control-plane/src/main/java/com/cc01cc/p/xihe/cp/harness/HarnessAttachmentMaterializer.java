package com.cc01cc.p.xihe.cp.harness;

import java.io.InputStream;
import java.util.UUID;

public interface HarnessAttachmentMaterializer {
    UUID materialize(
            UUID workspaceId,
            UUID ownerUserId,
            String filename,
            String mimeType,
            long sizeBytes,
            InputStream content);
    default void discard(UUID workspaceId, UUID ownerUserId, UUID fileId) {
    }
}
