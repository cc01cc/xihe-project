package com.cc01cc.p.xihe.cp.runtime;

import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Locale;
import java.util.function.Predicate;

/** One restart-safe download target and its integrity bounds. */
public record ResumableDownloadRequest(
        URI source,
        Path cacheDirectory,
        String partialFileName,
        String finalFileName,
        long expectedBytes,
        long maxBytes,
        String expectedSha256,
        Duration timeout,
        Predicate<URI> uriValidator) {

    public ResumableDownloadRequest {
        expectedSha256 = expectedSha256 == null || expectedSha256.isBlank()
                ? null : expectedSha256.trim().toLowerCase(Locale.ROOT);
        timeout = timeout == null ? Duration.ofMinutes(10) : timeout;
        if (source == null || cacheDirectory == null
                || partialFileName == null || partialFileName.isBlank()
                || finalFileName == null || finalFileName.isBlank()) {
            throw new ResumableDownloadException(ResumableDownloader.PATH_ESCAPE,
                    "Download source, cache directory and file names are required",
                    false, false);
        }
        if (expectedBytes < 0 || maxBytes < 0) {
            throw new IllegalArgumentException("Download byte bounds must not be negative");
        }
    }
}
