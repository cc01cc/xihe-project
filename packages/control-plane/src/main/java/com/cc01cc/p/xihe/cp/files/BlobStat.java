package com.cc01cc.p.xihe.cp.files;

import java.time.Instant;

public record BlobStat(String storageKey, long sizeBytes, Instant modifiedAt) {
    public BlobStat {
        if (storageKey == null || sizeBytes < 0 || modifiedAt == null) {
            throw new IllegalArgumentException("Invalid blob stat");
        }
    }
}
