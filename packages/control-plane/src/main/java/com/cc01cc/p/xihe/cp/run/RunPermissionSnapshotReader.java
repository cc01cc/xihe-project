package com.cc01cc.p.xihe.cp.run;

import com.fasterxml.jackson.databind.JsonNode;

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
}
