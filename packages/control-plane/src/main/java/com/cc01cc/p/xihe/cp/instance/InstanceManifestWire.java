package com.cc01cc.p.xihe.cp.instance;

import java.util.List;
import java.util.Map;
import java.util.UUID;

public final class InstanceManifestWire {
    private InstanceManifestWire() {
    }
    public record View(
            int schemaVersion,
            UUID instanceId,
            String purpose,
            String description,
            String dataRoot,
            Versions versions,
            Ports ports,
            List<StorageRoot> storageRoots,
            Map<String, String> labels,
            List<Note> notes,
            long revision,
            String sha256,
            String createdAt,
            String updatedAt) {
    }
    public record Versions(String app, String pg, String node, String mxc) {
    }
    public record Ports(int ui, int cp, int agent, int runtime, int pg) {
    }
    public record StorageRoot(
            String rootId,
            String kind,
            String path,
            long quotaBytes,
            int priority,
            boolean enabled) {
    }
    public record Note(String id, String path, String text, String author, String createdAt) {
    }
    public record Patch(
            Long expectedRevision,
            String expectedSha256,
            String description,
            String purpose,
            List<StorageRoot> storageRoots,
            List<String> removeStorageRootIds,
            Map<String, String> labels,
            List<Note> notes,
            List<String> removeLabelKeys,
            List<String> removeNoteIds) {
    }
}
