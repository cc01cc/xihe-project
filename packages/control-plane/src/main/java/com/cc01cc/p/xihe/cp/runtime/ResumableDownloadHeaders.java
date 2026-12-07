package com.cc01cc.p.xihe.cp.runtime;

import java.net.http.HttpHeaders;
import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** HTTP response interpretation for {@link ResumableDownloader}. */
final class ResumableDownloadHeaders {

    private static final Pattern CONTENT_RANGE =
            Pattern.compile("bytes\\s+(\\d+)-(\\d+)/(\\d+|\\*)");
    private static final Pattern UNSATISFIED_RANGE =
            Pattern.compile("bytes\\s+\\*/(\\d+)");

    private ResumableDownloadHeaders() {}

    static boolean isRedirect(int status) {
        return status == 301 || status == 302 || status == 303
                || status == 307 || status == 308;
    }

    static ResumableDownloadException httpFailure(int status, HttpHeaders headers) {
        boolean retryable = status == 408 || status == 429 || status >= 500;
        return new ResumableDownloadException(ResumableDownloader.HTTP_ERROR,
                "Download answered HTTP " + status, retryable, false, null,
                retryAfter(headers));
    }

    static long totalBytes(
            ResumableDownloadRequest request, HttpHeaders headers, int status) {
        if (status == 206) {
            return parseContentRange(headers.firstValue("content-range").orElse(null)).total();
        }
        String raw = headers.firstValue("content-length").orElse(null);
        if (raw == null) {
            return request.expectedBytes();
        }
        try {
            long length = Long.parseLong(raw);
            return request.expectedBytes() > 0 ? request.expectedBytes() : length;
        } catch (NumberFormatException ignored) {
            return request.expectedBytes();
        }
    }

    static void verifyRange(
            ResumableDownloadRequest request,
            HttpHeaders headers,
            int status,
            long offset,
            ResumableDownloadCache.Sidecar previous) {
        if (status != 206) {
            return;
        }
        ContentRange range = parseContentRange(
                headers.firstValue("content-range").orElse(null));
        if (range.start() != offset || range.end() < range.start()) {
            throw new ResumableDownloadException(ResumableDownloader.RANGE_MISMATCH,
                    "Content-Range does not start at the local offset " + offset,
                    true, true);
        }
        long expected = request.expectedBytes() > 0
                ? request.expectedBytes() : (previous == null ? 0L : previous.totalBytes());
        if (expected > 0 && range.total() > 0 && range.total() != expected) {
            throw new ResumableDownloadException(ResumableDownloader.RANGE_MISMATCH,
                    "Content-Range total " + range.total() + " does not match " + expected,
                    true, true);
        }
    }

    static void verifyValidator(
            int status,
            long offset,
            String etag,
            String lastModified,
            ResumableDownloadCache.Sidecar previous) {
        if (status != 206 || offset <= 0 || previous == null) {
            return;
        }
        if (etag != null && previous.etag() != null && !etag.equals(previous.etag())) {
            throw new ResumableDownloadException(ResumableDownloader.RANGE_MISMATCH,
                    "ETag changed during a ranged download", true, true);
        }
        if (etag == null && previous.etag() == null
                && lastModified != null && previous.lastModified() != null
                && !lastModified.equals(previous.lastModified())) {
            throw new ResumableDownloadException(ResumableDownloader.RANGE_MISMATCH,
                    "Last-Modified changed during a ranged download", true, true);
        }
    }

    static Long unsatisfiedTotal(String raw) {
        if (raw == null) {
            return null;
        }
        Matcher matcher = UNSATISFIED_RANGE.matcher(raw.trim());
        return matcher.matches() ? Long.parseLong(matcher.group(1)) : null;
    }

    private static Optional<Duration> retryAfter(HttpHeaders headers) {
        String raw = headers.firstValue("retry-after").orElse(null);
        if (raw == null || raw.isBlank()) {
            return Optional.empty();
        }
        try {
            long seconds = Long.parseLong(raw.trim());
            return Optional.of(Duration.ofSeconds(Math.max(0L, Math.min(seconds, 300L))));
        } catch (NumberFormatException ignored) {
            try {
                ZonedDateTime at = ZonedDateTime.parse(raw.trim(),
                        DateTimeFormatter.RFC_1123_DATE_TIME);
                Duration wait = Duration.between(Instant.now(), at.toInstant());
                return Optional.of(wait.isNegative() ? Duration.ZERO : wait);
            } catch (DateTimeParseException error) {
                return Optional.empty();
            }
        }
    }

    private static ContentRange parseContentRange(String raw) {
        if (raw == null) {
            throw new ResumableDownloadException(ResumableDownloader.RANGE_MISMATCH,
                    "206 response is missing Content-Range", true, true);
        }
        Matcher matcher = CONTENT_RANGE.matcher(raw.trim());
        if (!matcher.matches()) {
            throw new ResumableDownloadException(ResumableDownloader.RANGE_MISMATCH,
                    "Content-Range is not a byte range", true, true);
        }
        long start = Long.parseLong(matcher.group(1));
        long end = Long.parseLong(matcher.group(2));
        long total = "*".equals(matcher.group(3))
                ? -1L : Long.parseLong(matcher.group(3));
        return new ContentRange(start, end, total);
    }

    private record ContentRange(long start, long end, long total) {}
}
