package com.cc01cc.p.xihe.cp.runtime;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * Common contract for product-managed language runtimes.
 *
 * <p>Only {@code node} is implemented today. Future runtimes (for example {@code uv}) reuse the
 * same status/install/uninstall/resolve shape instead of adding another install manager. A runtime
 * is always addressed by an XH-owned absolute executable; a system PATH hit is never accepted as a
 * managed installation.</p>
 */
public interface ManagedRuntimeService {

    String STATE_NOT_INSTALLED = "not_installed";
    String STATE_DOWNLOADING = "downloading";
    String STATE_VERIFYING = "verifying";
    String STATE_INSTALLING = "installing";
    String STATE_INSTALLED = "installed";
    String STATE_INVALID = "invalid";
    String STATE_FAILED = "failed";

    String kind();

    RuntimeStatus status();

    RuntimeStatus install(String actorUserId);

    RuntimeStatus uninstall(String actorUserId);

    ResolvedCommand resolve(String command, List<String> arguments);

    Map<String, String> environment();

    record RuntimeStatus(
            String kind,
            String version,
            String platform,
            String state,
            String installDir,
            String executablePath,
            String sourceKind,
            String source,
            long downloadBytes,
            long downloadedBytes,
            long installedBytes,
            String probedVersion,
            boolean pathIsolated,
            String errorCode,
            String errorDetail,
            boolean resumable,
            long partialBytes,
            Instant lastAttemptAt,
            Instant checkedAt) {}

    record ResolvedCommand(String command, List<String> arguments) {}
}
