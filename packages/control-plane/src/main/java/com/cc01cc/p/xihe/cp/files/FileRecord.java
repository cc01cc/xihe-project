package com.cc01cc.p.xihe.cp.files;

import java.time.Instant;
import java.util.UUID;

public record FileRecord(
        UUID id,
        UUID blobId,
        UUID ownerUserId,
        UUID workspaceId,
        String filename,
        String kind,
        String status,
        String metadataJson,
        Instant createdAt,
        Instant deletedAt) {
}
