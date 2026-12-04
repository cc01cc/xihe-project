package com.cc01cc.p.xihe.cp.harness;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/** Test-only raw snapshot store; bytes stay in memory. */
final class InMemoryHarnessRawSnapshotStore implements HarnessRawSnapshotStore {

    private final Map<String, Snapshot> snapshots = new LinkedHashMap<>();
    private final Map<UUID, byte[]> bytes = new LinkedHashMap<>();
    private final Map<String, Retention> retention = new LinkedHashMap<>();

    @Override
    public void save(SaveRequest request) {
        UUID fileId = UUID.randomUUID();
        bytes.put(fileId, request.raw().bytes());
        Snapshot snapshot = new Snapshot(
                UUID.randomUUID(), request.workspaceId(), request.sourceId(),
                request.sourceSessionId(), request.format().harnessKind(),
                request.format().family(), request.format().version(),
                request.format().adapterVersion(), "zstd-multiframe",
                request.raw().bytes().length, request.raw().byteHash(),
                request.raw().frames().size(), request.raw().headerJson(), fileId,
                request.projectionHash(), request.eventCount(), request.edgeCount(),
                request.taskCount(), request.todoCount(), request.subagentCount(),
                Instant.now());
        snapshots.put(key(request.workspaceId(), request.sourceSessionId()), snapshot);
        retention.put(key(request.workspaceId(), request.sourceSessionId()),
                new Retention(snapshot.id(), fileId, request.ownerUserId(),
                        Instant.now().plusSeconds(86_400), "retained"));
    }

    @Override
    public Optional<Snapshot> find(UUID workspaceId, String sourceSessionId) {
        return Optional.ofNullable(snapshots.get(key(workspaceId, sourceSessionId)));
    }

    @Override
    public byte[] readBytes(UUID workspaceId, UUID storageFileId) {
        byte[] value = bytes.get(storageFileId);
        if (value == null) {
            throw new HarnessReplayException("HARNESS_RAW_MISSING", "raw bytes are missing");
        }
        return value;
    }

    @Override
    public void markReplayed(UUID workspaceId, String sourceSessionId, Instant at) {
        Snapshot snapshot = snapshots.get(key(workspaceId, sourceSessionId));
        if (snapshot != null) {
            snapshots.put(key(workspaceId, sourceSessionId), new Snapshot(
                    snapshot.id(), snapshot.workspaceId(), snapshot.sourceId(),
                    snapshot.sourceSessionId(), snapshot.harnessKind(),
                    snapshot.formatFamily(), snapshot.formatVersion(),
                    snapshot.adapterVersion(), snapshot.compression(),
                    snapshot.byteSize(), snapshot.byteHash(), snapshot.frameCount(),
                    snapshot.sessionHeaderJson(), snapshot.storageFileId(),
                    snapshot.projectionHash(), snapshot.eventCount(), snapshot.edgeCount(),
                    snapshot.taskCount(), snapshot.todoCount(), snapshot.subagentCount(),
                    snapshot.createdAt()));
        }
    }

    void remove(UUID workspaceId, String sourceSessionId) {
        Snapshot removed = snapshots.remove(key(workspaceId, sourceSessionId));
        if (removed != null) {
            bytes.remove(removed.storageFileId());
        }
    }

    void replaceBytes(UUID workspaceId, String sourceSessionId, byte[] replacement) {
        Snapshot snapshot = snapshots.get(key(workspaceId, sourceSessionId));
        bytes.put(snapshot.storageFileId(), replacement);
    }

    @Override
    public Optional<Retention> retention(UUID workspaceId, String sourceSessionId) {
        return Optional.ofNullable(retention.get(key(workspaceId, sourceSessionId)));
    }

    @Override
    public boolean purge(UUID workspaceId, String sourceSessionId) {
        Snapshot removed = snapshots.remove(key(workspaceId, sourceSessionId));
        if (removed != null) {
            bytes.remove(removed.storageFileId());
            retention.remove(key(workspaceId, sourceSessionId));
        }
        return removed != null;
    }

    Snapshot snapshot(UUID workspaceId, String sourceSessionId) {
        return snapshots.get(key(workspaceId, sourceSessionId));
    }

    private static String key(UUID workspaceId, String sourceSessionId) {
        return workspaceId + "\0" + sourceSessionId;
    }
}
