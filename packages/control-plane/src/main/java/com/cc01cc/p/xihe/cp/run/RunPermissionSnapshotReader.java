package com.cc01cc.p.xihe.cp.run;

import tools.jackson.databind.JsonNode;

import java.util.Optional;

/**
 * Read port for the frozen permission snapshot of one Run.
 *
 * <p>The run-root contract lives in {@link RunRootGrantsService}; the chat slice owns the
 * persistence lookup and implements this port. Policy parsing and consumers therefore never
 * depend on {@code ChatRun} or {@code ChatRunRepository}.</p>
 */
public interface RunPermissionSnapshotReader {

    Optional<JsonNode> snapshotForRun(String runId);

    /**
     * Workspace that owns this Run, when the reader can resolve it. The frozen
     * snapshot stores root ids, not host paths; the workspace declaration is the
     * only source for the path that a per-call target must be matched against.
     *
     * <p>The default keeps read-only projections/tests that only exercise the
     * snapshot contract source-compatible. A missing workspace means the caller
     * cannot narrow by target and must stay on the frozen run set.</p>
     */
    default String workspaceIdForRun(String runId) {
        return null;
    }

    /**
     * The Run's frozen working-root id. This is read from the Run snapshot and
     * must never be re-resolved from the Workspace default or root order.
     */
    default Optional<String> workingRootIdForRun(String runId) {
        return Optional.empty();
    }
}
