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
}
