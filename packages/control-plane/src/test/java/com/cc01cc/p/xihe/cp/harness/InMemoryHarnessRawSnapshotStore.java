package com.cc01cc.p.xihe.cp.harness;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/** Test-only raw snapshot store; bytes stay in memory. */
final class InMemoryHarnessRawSnapshotStore implements HarnessRawSnapshotStore {

    private final Map<String, Snapshot> snapshots = new LinkedHashMap<>();
    private final Map<UUID, byte[]> bytes = new LinkedHashMap<>();
    private final Map<String, List<Frame>> frames = new LinkedHashMap<>();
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
        frames.put(key(request.workspaceId(), request.sourceSessionId()),
                new ArrayList<>(HarnessRawSnapshotStore.frames(request.raw())));
        retention.put(key(request.workspaceId(), request.sourceSessionId()),
                new Retention(snapshot.id(), request.sourceSessionId(), fileId,
                        request.ownerUserId(), Instant.now().plusSeconds(86_400),
                        "retained", null));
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
    public List<Frame> frames(UUID workspaceId, UUID snapshotId) {
        for (Map.Entry<String, Snapshot> entry : snapshots.entrySet()) {
            if (entry.getValue().id().equals(snapshotId)) {
                return List.copyOf(frames.getOrDefault(entry.getKey(), List.of()));
            }
        }
        return List.of();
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
    public List<UUID> workspacesForRetentionSweep() {
        return snapshots.keySet().stream()
                .map(key -> UUID.fromString(key.substring(0, key.indexOf('\0'))))
                .distinct()
                .toList();
    }

    @Override
    public List<Retention> retainedDue(UUID workspaceId, Instant now, int limit) {
        return retention.entrySet().stream()
                .filter(entry -> entry.getKey().startsWith(workspaceId + "\0"))
                .map(Map.Entry::getValue)
                .filter(value -> "retained".equals(value.deletionState()))
                .filter(value -> value.retainUntil() != null
                        && !now.isBefore(value.retainUntil()))
                .limit(Math.max(1, limit))
                .toList();
    }

    @Override
    public void markBlocked(UUID workspaceId, String sourceSessionId, Instant at) {
        Retention current = retention.get(key(workspaceId, sourceSessionId));
        if (current != null && "retained".equals(current.deletionState())) {
            retention.put(key(workspaceId, sourceSessionId), new Retention(
                    current.snapshotId(), current.sourceSessionId(),
                    current.storageFileId(), current.ownerUserId(),
                    current.retainUntil(), "blocked", current.purgedAt()));
        }
    }

    @Override
    public boolean purge(UUID workspaceId, String sourceSessionId, Instant at) {
        String key = key(workspaceId, sourceSessionId);
        Retention current = retention.get(key);
        if (current == null || !"retained".equals(current.deletionState())) {
            return false;
        }
        bytes.remove(current.storageFileId());
        frames.remove(key);
        retention.put(key, new Retention(current.snapshotId(), sourceSessionId,
                null, current.ownerUserId(), current.retainUntil(), "purged", at));
        return true;
    }

    Snapshot snapshot(UUID workspaceId, String sourceSessionId) {
        return snapshots.get(key(workspaceId, sourceSessionId));
    }

    void replaceFrames(UUID workspaceId, String sourceSessionId, List<Frame> replacement) {
        frames.put(key(workspaceId, sourceSessionId), new ArrayList<>(replacement));
    }

    void removeFrames(UUID workspaceId, String sourceSessionId) {
        frames.put(key(workspaceId, sourceSessionId), new ArrayList<>());
    }

    private static String key(UUID workspaceId, String sourceSessionId) {
        return workspaceId + "\0" + sourceSessionId;
    }
}
