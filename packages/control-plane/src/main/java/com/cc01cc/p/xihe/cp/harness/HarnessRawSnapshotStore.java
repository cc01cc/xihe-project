package com.cc01cc.p.xihe.cp.harness;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Durable original-bytes snapshot for one source session. */
public interface HarnessRawSnapshotStore {

    void save(SaveRequest request);

    Optional<Snapshot> find(UUID workspaceId, String sourceSessionId);

    byte[] readBytes(UUID workspaceId, UUID storageFileId);

    void markReplayed(UUID workspaceId, String sourceSessionId, Instant at);

    Optional<Retention> retention(UUID workspaceId, String sourceSessionId);

    /** Removes metadata and soft-deletes the CP file after the caller checked safety. */
    boolean purge(UUID workspaceId, String sourceSessionId);

    record SaveRequest(
            UUID workspaceId,
            UUID sourceId,
            UUID ownerUserId,
            String sourceSessionId,
            HarnessFormatRegistry.AdapterFormat format,
            HarnessSourceAdapter.RawSnapshot raw,
            int eventCount,
            int edgeCount,
            int taskCount,
            int todoCount,
            int subagentCount,
            String projectionHash) {
    }

    record Snapshot(
            UUID id,
            UUID workspaceId,
            UUID sourceId,
            String sourceSessionId,
            String harnessKind,
            String formatFamily,
            int formatVersion,
            String adapterVersion,
            String compression,
            long byteSize,
            String byteHash,
            int frameCount,
            String sessionHeaderJson,
            UUID storageFileId,
            String projectionHash,
            int eventCount,
            int edgeCount,
            int taskCount,
            int todoCount,
            int subagentCount,
            Instant createdAt) {
    }

    record Frame(
            int frameNo,
            long byteOffset,
            int compressedSize,
            String compressedHash,
            int uncompressedSize,
            int recordCount) {
    }

    record Retention(
            UUID snapshotId,
            UUID storageFileId,
            UUID ownerUserId,
            Instant retainUntil,
            String deletionState) {
    }

    static List<Frame> frames(HarnessSourceAdapter.RawSnapshot raw) {
        return raw.frames().stream()
                .map(frame -> new Frame(
                        frame.frameNo(), frame.byteOffset(), frame.compressedSize(),
                        frame.compressedHash(), frame.uncompressedSize(),
                        frame.recordCount()))
                .toList();
    }
}
