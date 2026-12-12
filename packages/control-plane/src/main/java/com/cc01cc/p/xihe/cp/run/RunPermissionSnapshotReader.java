package com.cc01cc.p.xihe.cp.run;

import tools.jackson.databind.JsonNode;
import java.util.Optional;

public interface RunPermissionSnapshotReader {
    Optional<JsonNode> snapshotForRun(String runId);
    default String workspaceIdForRun(String runId) {
        return null;
    }
    default Optional<String> workingRootIdForRun(String runId) {
        return Optional.empty();
    }
}
