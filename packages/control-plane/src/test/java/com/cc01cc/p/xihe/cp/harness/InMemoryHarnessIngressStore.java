package com.cc01cc.p.xihe.cp.harness;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Test-only ingress ledger that keeps the latest item per source session. */
final class InMemoryHarnessIngressStore implements HarnessIngressStore {

    private final Map<String, UUID> imports = new LinkedHashMap<>();
    private final Map<String, String> owners = new LinkedHashMap<>();
    private final Map<String, String> sourceKinds = new LinkedHashMap<>();
    private final Map<String, String> sourceIds = new LinkedHashMap<>();
    private final Map<String, ItemView> items = new LinkedHashMap<>();

    @Override
    public UUID startImport(Start start) {
        UUID importId = UUID.randomUUID();
        imports.put(importId.toString(), start.workspaceId());
        owners.put(importId.toString(), start.ownerPrincipalId());
        sourceKinds.put(importId.toString(), start.sourceKind());
        sourceIds.put(importId.toString(), start.sourceId());
        return importId;
    }

    @Override
    public void finishImport(UUID workspaceId, UUID importId, Finish finish) {
    }

    @Override
    public void recordItem(UUID workspaceId, UUID importId, Item item) {
        String owner = owners.get(importId == null ? "" : importId.toString());
        String sourceKind = sourceKinds.get(importId == null ? "" : importId.toString());
        String sourceId = sourceIds.get(importId == null ? "" : importId.toString());
        String status = item.status() == null ? "failed" : item.status();
        items.put(workspaceId + "\0" + item.sourceSessionId(), new ItemView(
                UUID.randomUUID(),
                importId,
                sourceKind,
                sourceId,
                owner,
                item.sourceSessionId(),
                status,
                item.completeness() == null
                        ? null : item.completeness().name().toLowerCase(java.util.Locale.ROOT),
                item.detection() == null ? null : item.detection().formatFamily(),
                item.detection() == null ? null : item.detection().formatVersion(),
                item.resolution() == null ? null : item.resolution().adapterVersion(),
                item.resolution() == null ? null : item.resolution().normalizedSchemaVersion(),
                item.resolution() == null ? null : item.resolution().projectionDomain(),
                item.detection() == null
                        ? null : item.detection().confidence().name().toLowerCase(
                                java.util.Locale.ROOT),
                item.detection() == null ? null : item.detection().evidence(),
                item.eventCount(),
                item.chunkCount(),
                item.attachmentCount(),
                item.errorCode(),
                item.errorDetail(),
                Instant.now(),
                Instant.now()));
    }

    @Override
    public void updateSourceDetection(
            UUID workspaceId,
            UUID sourceRowId,
            HarnessFormatRegistry.Detection detection,
            HarnessFormatRegistry.Resolution resolution) {
    }

    @Override
    public List<ItemView> listRecentItems(
            UUID workspaceId, String viewerPrincipalId, int limit) {
        List<ItemView> result = new ArrayList<>();
        for (ItemView item : items.values()) {
            if (viewerPrincipalId != null && viewerPrincipalId.equals(item.ownerPrincipalId())) {
                result.add(item);
            }
        }
        return result.stream().limit(Math.max(1, limit)).toList();
    }
}
