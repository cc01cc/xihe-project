package com.cc01cc.p.xihe.cp.runtime;

import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Predicate;

/**
 * Chunked, restart-safe HTTP downloader shared by managed runtimes and MCP packages.
 *
 * <p>The partial file and sidecar live in a caller-owned cache directory. A completed payload is
 * atomically renamed and the sidecar is removed. Network failures keep the partial so a later
 * process can resume with {@code Range}/{@code If-Range}; unsafe or corrupt partials are discarded.</p>
 */
public final class ResumableDownloader {

    static final String URI_INVALID = "DOWNLOAD_URI_INVALID";
    static final String REDIRECT_LIMIT = "DOWNLOAD_REDIRECT_LIMIT";
    static final String PATH_ESCAPE = "DOWNLOAD_PATH_ESCAPE";
    static final String HTTP_ERROR = "DOWNLOAD_HTTP_ERROR";
    static final String RANGE_MISMATCH = "DOWNLOAD_RANGE_MISMATCH";
    static final String SIZE_MISMATCH = "DOWNLOAD_SIZE_MISMATCH";
    static final String DIGEST_MISMATCH = "DOWNLOAD_DIGEST_MISMATCH";
    static final String IO_ERROR = "DOWNLOAD_IO_ERROR";

    private static final int DEFAULT_ATTEMPTS = 3;
    private static final Duration DEFAULT_BACKOFF = Duration.ofMillis(500);
    private static final Duration MAX_BACKOFF = Duration.ofSeconds(5);
    private static final int DEFAULT_MAX_REDIRECTS = 5;
    private static final int BUFFER_BYTES = 64 * 1024;
    private static final long SIDECAR_INTERVAL_BYTES = 1024 * 1024;
    private final ObjectMapper json;
    private final HttpClient http;
    private final int attempts;
    private final Duration initialBackoff;
    private final Duration maxBackoff;
    private final int maxRedirects;
    private final Sleeper sleeper;

    public ResumableDownloader(ObjectMapper json, HttpClient http) {
        this(json, http, DEFAULT_ATTEMPTS, DEFAULT_BACKOFF, MAX_BACKOFF,
                DEFAULT_MAX_REDIRECTS, Thread::sleep);
    }

    ResumableDownloader(
            ObjectMapper json,
            HttpClient http,
            int attempts,
            Duration initialBackoff,
            Duration maxBackoff,
            int maxRedirects,
            Sleeper sleeper) {
        this.json = json;
        this.http = http;
        this.attempts = attempts;
        this.initialBackoff = initialBackoff;
        this.maxBackoff = maxBackoff;
        this.maxRedirects = maxRedirects;
        this.sleeper = sleeper;
    }

    public Path download(ResumableDownloadRequest request, ProgressListener progress)
            throws IOException, InterruptedException {
        ResumableDownloadCache.Paths paths = ResumableDownloadCache.paths(request);
        Files.createDirectories(paths.cacheDirectory());
        if (Files.isRegularFile(paths.finalFile())
                && ResumableDownloadCache.completed(paths.finalFile(), request)) {
            Files.deleteIfExists(paths.sidecar());
            return paths.finalFile();
        }
        Files.deleteIfExists(paths.finalFile());
        ResumableDownloadException last = null;
        for (int attempt = 1; attempt <= attempts; attempt++) {
            try {
                return attemptOnce(request, paths, progress);
            } catch (ResumableDownloadException failure) {
                last = failure;
                if (failure.discardPartial()) {
                    ResumableDownloadCache.discard(paths);
                }
                if (!failure.retryable() || attempt == attempts) {
                    throw failure;
                }
                pause(failure.retryAfter().orElse(backoff(attempt)));
            } catch (IOException failure) {
                // A body that ends before the pinned size is a short read, not an unrecoverable
                // transport error. Keep the partial so the next attempt resumes from it.
                throw new ResumableDownloadException(SIZE_MISMATCH,
                        failure.getMessage(), true, false, failure);
            }
        }
        throw last == null
                ? new ResumableDownloadException(IO_ERROR, "Download did not run", false, false)
                : last;
    }

    public DownloadState state(ResumableDownloadRequest request) {
        try {
            ResumableDownloadCache.Paths paths = ResumableDownloadCache.paths(request);
            if (Files.isRegularFile(paths.finalFile())
                    && ResumableDownloadCache.completed(paths.finalFile(), request)) {
                long bytes = Files.size(paths.finalFile());
                return new DownloadState(true, false, bytes, bytes, null, null);
            }
            long partialBytes = Files.isRegularFile(paths.partialFile())
                    ? Files.size(paths.partialFile()) : 0L;
            ResumableDownloadCache.Sidecar sidecar =
                    ResumableDownloadCache.readSidecar(paths.sidecar(), json);
            long total = sidecar == null ? request.expectedBytes() : sidecar.totalBytes();
            boolean resumable = partialBytes > 0 && (total <= 0 || partialBytes < total);
            return new DownloadState(false, resumable, partialBytes, total,
                    sidecar == null ? null : sidecar.lastAttemptAt(),
                    sidecar == null ? null : sidecar.etag());
        } catch (IOException error) {
            return new DownloadState(false, false, 0L, request.expectedBytes(), null, null);
        }
    }

    public void clear(ResumableDownloadRequest request) throws IOException {
        ResumableDownloadCache.clear(ResumableDownloadCache.paths(request));
    }

    private Path attemptOnce(
            ResumableDownloadRequest request,
            ResumableDownloadCache.Paths paths,
            ProgressListener progress) throws IOException, InterruptedException {
        long offset = Files.isRegularFile(paths.partialFile())
                ? Files.size(paths.partialFile()) : 0L;
        ResumableDownloadCache.Sidecar previous =
                offset > 0 ? ResumableDownloadCache.readSidecar(paths.sidecar(), json) : null;
        if (offset > 0 && (!compatible(previous, request)
                || previous.validator() == null
                || (request.maxBytes() > 0 && offset > request.maxBytes()))) {
            ResumableDownloadCache.discard(paths);
            offset = 0L;
            previous = null;
        }
        if (offset == request.expectedBytes() && request.expectedBytes() > 0) {
            return finalizePartial(request, paths, offset);
        }
        Map<String, String> headers = new LinkedHashMap<>();
        if (offset > 0) {
            headers.put("Range", "bytes=" + offset + "-");
            headers.put("If-Range", previous.validator());
        }
        HttpResponse<InputStream> response = sendFollowingRedirects(request, headers);
        try (InputStream input = response.body()) {
            int status = response.statusCode();
            if (status == 416) {
                return unsatisfied(request, paths, response.headers(), offset);
            }
            if (status != 200 && status != 206) {
                throw ResumableDownloadHeaders.httpFailure(status, response.headers());
            }
            String etag = response.headers().firstValue("etag").orElse(null);
            String lastModified = response.headers().firstValue("last-modified").orElse(null);
            long total = ResumableDownloadHeaders.totalBytes(request, response.headers(), status);
            ResumableDownloadHeaders.verifyRange(
                    request, response.headers(), status, offset, previous);
            ResumableDownloadHeaders.verifyValidator(
                    status, offset, etag, lastModified, previous);
            boolean append = status == 206 && offset > 0;
            if (!append) {
                offset = 0L;
            }
            ResumableDownloadCache.Sidecar next = new ResumableDownloadCache.Sidecar(
                    request.source().toString(), etag, lastModified, total, offset,
                    request.expectedSha256(),
                    previous == null || previous.createdAt() == null
                            ? Instant.now() : previous.createdAt(),
                    Instant.now());
            ResumableDownloadCache.writeSidecar(paths.sidecar(), next, json);
            long written = copy(request, paths, input, append, offset, total, progress, next);
            long expected = request.expectedBytes() > 0 ? request.expectedBytes() : total;
            if (expected > 0 && written != expected) {
                throw new ResumableDownloadException(SIZE_MISMATCH,
                        "Download ended at " + written + " of " + expected + " bytes",
                        true, false);
            }
            next = next.withProgress(written, Instant.now());
            ResumableDownloadCache.writeSidecar(paths.sidecar(), next, json);
            verifyDigest(request, paths.partialFile());
            ResumableDownloadCache.publish(paths);
            return paths.finalFile();
        }
    }

    private Path unsatisfied(
            ResumableDownloadRequest request,
            ResumableDownloadCache.Paths paths,
            java.net.http.HttpHeaders headers,
            long offset) throws IOException {
        String raw = headers.firstValue("content-range").orElse(null);
        Long total = ResumableDownloadHeaders.unsatisfiedTotal(raw);
        if (total != null && total == offset
                && (request.expectedBytes() <= 0 || request.expectedBytes() == offset)) {
            return finalizePartial(request, paths, offset);
        }
        throw new ResumableDownloadException(RANGE_MISMATCH,
                "Download answered 416 at offset " + offset, true, false);
    }

    private HttpResponse<InputStream> sendFollowingRedirects(
            ResumableDownloadRequest request,
            Map<String, String> headers) throws IOException, InterruptedException {
        if (http.followRedirects() != HttpClient.Redirect.NEVER) {
            throw new ResumableDownloadException(URI_INVALID,
                    "The downloader requires an HTTP client that never follows redirects",
                    false, false);
        }
        URI current = validateUri(request, request.source());
        for (int redirect = 0; redirect <= maxRedirects; redirect++) {
            HttpRequest.Builder builder = HttpRequest.newBuilder(current)
                    .timeout(request.timeout());
            headers.forEach(builder::header);
            HttpResponse<InputStream> response;
            try {
                response = http.send(builder.GET().build(),
                        HttpResponse.BodyHandlers.ofInputStream());
            } catch (IOException network) {
                throw new ResumableDownloadException(IO_ERROR, network.getMessage(),
                        true, false, network);
            }
            int status = response.statusCode();
            if (!ResumableDownloadHeaders.isRedirect(status)) {
                return response;
            }
            response.body().close();
            String location = response.headers().firstValue("location").orElse(null);
            if (location == null || location.isBlank()) {
                throw new ResumableDownloadException(HTTP_ERROR,
                        "Redirect response has no Location header", false, false);
            }
            if (redirect == maxRedirects) {
                throw redirectLimit();
            }
            URI next;
            try {
                next = current.resolve(location);
            } catch (IllegalArgumentException error) {
                throw new ResumableDownloadException(URI_INVALID,
                        "Redirect target is not a URI", false, false, error);
            }
            current = validateUri(request, next);
        }
        throw redirectLimit();
    }

    private static URI validateUri(ResumableDownloadRequest request, URI uri) {
        String scheme = uri == null ? null : uri.getScheme();
        if (uri == null || uri.getHost() == null || uri.getHost().isBlank()
                || scheme == null
                || (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme))) {
            throw new ResumableDownloadException(URI_INVALID,
                    "Download URL must be an absolute http(s) URL", false, false);
        }
        Predicate<URI> validator = request.uriValidator();
        if (validator != null && !validator.test(uri)) {
            throw new ResumableDownloadException(URI_INVALID,
                    "Download URL is outside the allowed endpoint set", false, false);
        }
        return uri;
    }

    private static ResumableDownloadException redirectLimit() {
        return new ResumableDownloadException(REDIRECT_LIMIT,
                "Download exceeded its redirect limit", false, false);
    }

    private long copy(
            ResumableDownloadRequest request,
            ResumableDownloadCache.Paths paths,
            InputStream input,
            boolean append,
            long offset,
            long total,
            ProgressListener progress,
            ResumableDownloadCache.Sidecar sidecar)
            throws IOException {
        long written = offset;
        long nextPersist = offset + SIDECAR_INTERVAL_BYTES;
        progress.update(written, total);
        StandardOpenOption[] options = append
                ? new StandardOpenOption[] {StandardOpenOption.CREATE, StandardOpenOption.APPEND}
                : new StandardOpenOption[] {StandardOpenOption.CREATE,
                    StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE};
        try (OutputStream output = Files.newOutputStream(paths.partialFile(), options)) {
            byte[] buffer = new byte[BUFFER_BYTES];
            int read;
            while ((read = input.read(buffer)) >= 0) {
                if (read == 0) {
                    continue;
                }
                written += read;
                if (request.maxBytes() > 0 && written > request.maxBytes()) {
                    throw new ResumableDownloadException(SIZE_MISMATCH,
                            "Download exceeded " + request.maxBytes() + " bytes",
                            false, true);
                }
                output.write(buffer, 0, read);
                output.flush();
                progress.update(written, total);
                if (written >= nextPersist) {
                    ResumableDownloadCache.writeSidecar(paths.sidecar(),
                            sidecar.withProgress(written, Instant.now()), json);
                    nextPersist = written + SIDECAR_INTERVAL_BYTES;
                }
            }
        }
        return written;
    }

    private static Path finalizePartial(
            ResumableDownloadRequest request,
            ResumableDownloadCache.Paths paths,
            long offset) throws IOException {
        if (request.expectedBytes() > 0 && offset != request.expectedBytes()) {
            throw new ResumableDownloadException(SIZE_MISMATCH,
                    "Partial size " + offset + " does not match " + request.expectedBytes(),
                    false, true);
        }
        verifyDigest(request, paths.partialFile());
        ResumableDownloadCache.publish(paths);
        return paths.finalFile();
    }

    private static void verifyDigest(ResumableDownloadRequest request, Path file)
            throws IOException {
        if (request.expectedSha256() == null) {
            return;
        }
        String actual = ResumableDownloadCache.sha256(file);
        if (!actual.equalsIgnoreCase(request.expectedSha256())) {
            throw new ResumableDownloadException(DIGEST_MISMATCH,
                    "Downloaded sha256 " + actual + " does not match the pinned digest",
                    true, true);
        }
    }

    private static boolean compatible(
            ResumableDownloadCache.Sidecar sidecar,
            ResumableDownloadRequest request) {
        return sidecar != null
                && request.source().toString().equals(sidecar.source())
                && (request.expectedBytes() <= 0
                    || sidecar.totalBytes() <= 0
                    || sidecar.totalBytes() == request.expectedBytes());
    }

    private Duration backoff(int attempt) {
        long multiplier = 1L << Math.min(attempt - 1, 16);
        Duration candidate = initialBackoff.multipliedBy(multiplier);
        return candidate.compareTo(maxBackoff) > 0 ? maxBackoff : candidate;
    }

    private void pause(Duration duration) throws InterruptedException {
        if (!duration.isZero() && !duration.isNegative()) {
            sleeper.sleep(duration);
        }
    }

    /** Download progress callback; the total may be unknown until response headers arrive. */
    @FunctionalInterface
    public interface ProgressListener {
        void update(long downloadedBytes, long totalBytes);
    }

    /** Current cache state, including whether a retained partial can be resumed. */
    public record DownloadState(
            boolean complete,
            boolean resumable,
            long partialBytes,
            long totalBytes,
            Instant lastAttemptAt,
            String etag) {}

    @FunctionalInterface
    interface Sleeper {
        void sleep(Duration duration) throws InterruptedException;
    }

}
