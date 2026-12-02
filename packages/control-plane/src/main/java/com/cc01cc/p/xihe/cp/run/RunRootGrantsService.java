package com.cc01cc.p.xihe.cp.run;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * task-1723 / D-1982: the CP-frozen root set of one Run.
 *
 * <p>This service is the single reader of {@code ChatRun.permission_snapshot.roots}.
 * Runtime consumes the result; it never re-resolves grants. A missing run or a
 * non-scoped snapshot returns {@code Optional.empty()} (workspace mode), while a
 * scoped snapshot with no roots returns {@code Optional.of(List.of())} so the
 * caller can fail closed.</p>
 */
@Service
public class RunRootGrantsService {

    private final RunPermissionSnapshotReader snapshots;
    private final ObjectMapper objectMapper;

    public RunRootGrantsService(RunPermissionSnapshotReader snapshots,
                                ObjectMapper objectMapper) {
        this.snapshots = snapshots;
        this.objectMapper = objectMapper;
    }

    public Optional<List<Map<String, String>>> forRun(String runId) {
        JsonNode snapshot = snapshots.snapshotForRun(runId).orElse(null);
        if (snapshot == null || !"scoped".equals(snapshot.path("isolation").asText(""))) {
            return Optional.empty();
        }
        JsonNode roots = snapshot.path("roots");
        if (!roots.isArray()) {
            return Optional.of(List.of());
        }
        List<Map<String, String>> grants = new ArrayList<>();
        for (JsonNode root : roots) {
            String rootId = root.path("rootId").asText("");
            String access = root.path("access").asText("");
            if (rootId.isBlank() || !("read".equals(access) || "write".equals(access))) {
                return Optional.of(List.of());
            }
            Map<String, String> grant = new LinkedHashMap<>();
            grant.put("rootId", rootId);
            grant.put("access", access);
            grants.add(Map.copyOf(grant));
        }
        return Optional.of(List.copyOf(grants));
    }

    /** JSON array for the Runtime MCP header; empty for workspace-mode runs. */
    public Optional<String> headerForRun(String runId) {
        Optional<List<Map<String, String>>> grants = forRun(runId);
        if (grants.isEmpty()) {
            return Optional.empty();
        }
        try {
            return Optional.of(objectMapper.writeValueAsString(grants.get()));
        } catch (Exception error) {
            throw new IllegalStateException("root grants could not be serialized", error);
        }
    }

}
