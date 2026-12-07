package com.cc01cc.p.xihe.cp.run;

import tools.jackson.databind.JsonNode;
import java.util.List;
import java.util.Map;
import java.util.Optional;

public interface RunRootGrants {
    Optional<String> headerForRun(String runId);

    Optional<List<Map<String, String>>> forCall(String runId, String toolName, JsonNode arguments);

    Optional<String> headerForCall(String runId, String toolName, JsonNode arguments);

    /** The Run's frozen working-root id, never a Workspace-default re-resolution. */
    default Optional<String> workingRootIdForRun(String runId) {
        return Optional.empty();
    }
}
