package com.cc01cc.p.xihe.cp.workspace.service;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

public final class LegacySliceBoundary {
    private LegacySliceBoundary() {}
    public record RootRef(String rootId, String hostPath, Instant declaredAt) {}
    public record LegacyRoot(String rootId, String path, Instant declaredAt) {}
    public static List<LegacyRoot> legacyChildRoots(List<RootRef> roots, String sliceRootId,
            Instant sliceCapturedAt) {
        if (roots == null || roots.isEmpty() || sliceRootId == null || sliceCapturedAt == null) {
            return List.of();
        }
        RootRef sliceRoot = roots.stream()
                .filter(Objects::nonNull)
                .filter(root -> sliceRootId.equals(root.rootId()))
                .findFirst()
                .orElse(null);
        if (sliceRoot == null) {
            return List.of();
        }
        String base = normalize(sliceRoot.hostPath());
        if (base.isEmpty()) {
            return List.of();
        }
        List<LegacyRoot> legacy = new ArrayList<>();
        for (RootRef root : roots) {
            if (root == null || root.rootId() == null || root.rootId().equals(sliceRootId)) {
                continue;
            }
            String candidate = normalize(root.hostPath());
            if (candidate.isEmpty() || !candidate.startsWith(base + "/")) {
                continue;
            }
            Instant declaredAt = root.declaredAt();
            if (declaredAt != null && sliceCapturedAt.isAfter(declaredAt)) {
                continue;
            }
            legacy.add(new LegacyRoot(root.rootId(), candidate.substring(base.length() + 1),
                    declaredAt));
        }
        legacy.sort((left, right) -> left.path().compareTo(right.path()));
        return List.copyOf(legacy);
    }
    private static String normalize(String path) {
        return path == null
                ? ""
                : path.replace('\\', '/').replaceAll("/+$", "").toLowerCase(Locale.ROOT);
    }
}
