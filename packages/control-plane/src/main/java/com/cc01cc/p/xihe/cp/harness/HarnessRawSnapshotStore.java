package com.cc01cc.p.xihe.cp.harness;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface HarnessRawSnapshotStore {
    void save(SaveRequest request);
    Optional<Snapshot> find(UUID workspaceId, String sourceSessionId);
    byte[] readBytes(UUID workspaceId, UUID storageFileId);
    List<Frame> frames(UUID workspaceId, UUID snapshotId);
    void markReplayed(UUID workspaceId, String sourceSessionId, Instant at);
    Optional<Retention> retention(UUID workspaceId, String sourceSessionId);
    List<UUID> workspacesForRetentionSweep();
    List<Retention> retainedDue(UUID workspaceId, Instant now, int limit);
    void markBlocked(UUID workspaceId, String sourceSessionId, Instant at);
    boolean purge(UUID workspaceId, String sourceSessionId, Instant at);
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
            String sourceSessionId,
            UUID storageFileId,
            UUID ownerUserId,
            Instant retainUntil,
            String deletionState,
            Instant purgedAt) {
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
